"""CLI entry point for pairing and running the Cathode Android TV sidecar."""

from __future__ import annotations

import argparse
import asyncio
import logging
import os
import signal
import sys
from typing import TYPE_CHECKING, Any

from androidtvremote2 import AndroidTVRemote, CannotConnect, ConnectionClosed, InvalidAuth

from .certs import CertificateError, ensure_cert_pair, verify_cert_pair
from .config import (
    DEFAULT_API_PORT,
    DEFAULT_CLIENT_NAME,
    DEFAULT_CONNECT_TIMEOUT_S,
    DEFAULT_PAIR_PORT,
    DEFAULT_PORT,
    LOOPBACK_HOST,
    SidecarConfig,
    resolve_cert_paths,
    validate_bind_host,
    validate_port,
)
from .remote import AndroidTVRemoteAdapter, RemoteManager
from .server import start_server
from .validation import ValidationError, validate_pairing_pin

if TYPE_CHECKING:
    from collections.abc import Callable, Sequence

LOGGER = logging.getLogger("cathode_sidecar.cli")

MAX_PIN_ATTEMPTS = 3


def _env_int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    return int(raw)


def _env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    return raw.strip().lower() not in {"0", "false", "no", "off"}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="cathode-sidecar",
        description="Cathode v1 local Android TV Remote v2 sidecar (127.0.0.1 only).",
    )
    parser.add_argument(
        "--log-level",
        default=os.environ.get("CATHODE_LOG_LEVEL", "INFO"),
        choices=("DEBUG", "INFO", "WARNING", "ERROR"),
        help="Logging verbosity (default: INFO).",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    # Shared options
    def _add_common(subparser: argparse.ArgumentParser) -> None:
        subparser.add_argument(
            "--host",
            default=os.environ.get("CATHODE_TV_HOST"),
            help="Android TV IP address or LAN hostname (or CATHODE_TV_HOST).",
        )
        subparser.add_argument(
            "--api-port",
            type=int,
            default=_env_int("CATHODE_API_PORT", DEFAULT_API_PORT),
            help=f"Android TV Remote API port (default: {DEFAULT_API_PORT}).",
        )
        subparser.add_argument(
            "--pair-port",
            type=int,
            default=_env_int("CATHODE_PAIR_PORT", DEFAULT_PAIR_PORT),
            help=f"Android TV pairing port (default: {DEFAULT_PAIR_PORT}).",
        )
        subparser.add_argument(
            "--client-name",
            default=os.environ.get("CATHODE_CLIENT_NAME", DEFAULT_CLIENT_NAME),
            help=f"Client name displayed on TV during pairing (default: {DEFAULT_CLIENT_NAME}).",
        )
        subparser.add_argument(
            "--cert-dir",
            default=os.environ.get("CATHODE_CERT_DIR"),
            help="Directory for private client.crt and client.key (mode 0700).",
        )
        subparser.add_argument(
            "--cert-file",
            default=os.environ.get("CATHODE_CERT_FILE"),
            help="Explicit path to client PEM certificate.",
        )
        subparser.add_argument(
            "--key-file",
            default=os.environ.get("CATHODE_KEY_FILE"),
            help="Explicit path to client PEM private key.",
        )

    pair_p = sub.add_parser("pair", help="Run interactive PIN pairing with an Android TV.")
    _add_common(pair_p)
    pair_p.add_argument(
        "--force-new-cert",
        action="store_true",
        help="Regenerate client certificate and private key before pairing.",
    )
    pair_p.add_argument(
        "--timeout",
        type=float,
        default=15.0,
        help="Pairing handshake timeout in seconds (default: 15.0).",
    )

    serve_p = sub.add_parser("serve", help="Run the 127.0.0.1 HTTP control sidecar.")
    _add_common(serve_p)
    serve_p.add_argument(
        "--bind",
        default=os.environ.get("CATHODE_SIDECAR_HOST", LOOPBACK_HOST),
        help=f"HTTP bind address (must be {LOOPBACK_HOST}).",
    )
    serve_p.add_argument(
        "--port",
        type=int,
        default=_env_int("CATHODE_SIDECAR_PORT", DEFAULT_PORT),
        help=f"Local HTTP listen port (default: {DEFAULT_PORT}).",
    )
    serve_p.add_argument(
        "--disable-ime",
        action="store_true",
        default=not _env_bool("CATHODE_ENABLE_IME", True),
        help="Disable Android TV IME feature (disables active_app and /text).",
    )
    serve_p.add_argument(
        "--connect-timeout",
        type=float,
        default=DEFAULT_CONNECT_TIMEOUT_S,
        help=f"Per-attempt TV connect timeout in seconds (default: {DEFAULT_CONNECT_TIMEOUT_S}).",
    )

    return parser


async def run_pair(
    args: argparse.Namespace,
    *,
    remote_factory: Callable[..., Any] = AndroidTVRemote,
    input_fn: Callable[[str], str] = input,
    output_fn: Callable[[str], None] = print,
) -> int:
    """Execute interactive PIN pairing and store private cert/key."""
    if not args.host or not args.host.strip():
        output_fn("Error: --host (or CATHODE_TV_HOST) is required for pairing.")
        return 2
    try:
        validate_port(args.api_port)
        validate_port(args.pair_port)
    except ValueError as exc:
        output_fn(f"Error: {exc}")
        return 2

    cert_file, key_file = resolve_cert_paths(args.cert_dir, args.cert_file, args.key_file)
    try:
        created = ensure_cert_pair(
            cert_file,
            key_file,
            args.client_name,
            force=args.force_new_cert,
        )
    except (CertificateError, OSError) as exc:
        output_fn(f"Error preparing client credentials: {exc}")
        return 1

    if created:
        output_fn(f"Generated private client certificate and key (0600): {cert_file}, {key_file}")
    else:
        output_fn(f"Using existing client certificate and key: {cert_file}, {key_file}")

    remote = remote_factory(
        client_name=args.client_name,
        certfile=str(cert_file),
        keyfile=str(key_file),
        host=args.host.strip(),
        api_port=args.api_port,
        pair_port=args.pair_port,
        loop=asyncio.get_running_loop(),
    )

    try:
        try:
            name, mac = await asyncio.wait_for(
                remote.async_get_name_and_mac(),
                timeout=args.timeout,
            )
            output_fn(f"Target Android TV: {name} ({mac}) at {args.host.strip()}:{args.pair_port}")
        except (CannotConnect, TimeoutError, OSError):
            # Best-effort device identification; proceed to pairing handshake.
            pass

        output_fn(f"Starting pairing with {args.host.strip()}:{args.pair_port}...")
        await asyncio.wait_for(remote.async_start_pairing(), timeout=args.timeout)
        output_fn("A 6-character hexadecimal PIN should now appear on your Android TV.")

        pin: str | None = None
        for attempt in range(1, MAX_PIN_ATTEMPTS + 1):
            try:
                raw_pin = input_fn("Enter 6-character hex PIN shown on TV: ")
            except (EOFError, KeyboardInterrupt):
                output_fn("\nPairing cancelled.")
                return 130
            try:
                pin = validate_pairing_pin(raw_pin)
                break
            except ValidationError as exc:
                output_fn(f"Invalid PIN ({exc}). Attempt {attempt}/{MAX_PIN_ATTEMPTS}.")

        if pin is None:
            output_fn("Error: too many invalid PIN format attempts.")
            return 1

        await asyncio.wait_for(remote.async_finish_pairing(pin), timeout=args.timeout)
        output_fn("Pairing succeeded!")
        output_fn(
            f"Run the sidecar with: cathode-sidecar serve --host {args.host.strip()} "
            f"--cert-file {cert_file} --key-file {key_file}"
        )
        return 0
    except TimeoutError:
        output_fn(f"Error: pairing timed out after {args.timeout:.1f}s.")
        return 1
    except CannotConnect as exc:
        output_fn(f"Error: cannot connect to Android TV for pairing ({exc}).")
        return 1
    except InvalidAuth as exc:
        output_fn(f"Error: pairing rejected by Android TV ({exc}).")
        return 1
    except ConnectionClosed as exc:
        output_fn(f"Error: pairing connection closed ({exc}).")
        return 1
    finally:
        remote.disconnect()


async def run_serve(
    args: argparse.Namespace,
    *,
    output_fn: Callable[[str], None] = print,
    stop_event: asyncio.Event | None = None,
) -> int:
    """Run the 127.0.0.1 HTTP sidecar until interrupted."""
    if not args.host or not args.host.strip():
        output_fn("Error: --host (or CATHODE_TV_HOST) is required.")
        return 2

    try:
        validate_bind_host(args.bind)
        validate_port(args.port)
        cert_file, key_file = resolve_cert_paths(args.cert_dir, args.cert_file, args.key_file)
        verify_cert_pair(cert_file, key_file)
        config = SidecarConfig(
            tv_host=args.host.strip(),
            cert_file=cert_file,
            key_file=key_file,
            bind_host=args.bind,
            port=args.port,
            api_port=args.api_port,
            pair_port=args.pair_port,
            client_name=args.client_name,
            enable_ime=not args.disable_ime,
            connect_timeout_s=args.connect_timeout,
        )
    except (ValueError, CertificateError) as exc:
        output_fn(f"Error: {exc}")
        return 2

    adapter = AndroidTVRemoteAdapter.from_config(config, loop=asyncio.get_running_loop())
    manager = RemoteManager(
        adapter,
        connect_timeout_s=config.connect_timeout_s,
        initial_backoff_s=config.initial_backoff_s,
        max_backoff_s=config.max_backoff_s,
        backoff_multiplier=config.backoff_multiplier,
        submit_delay_ms=config.submit_delay_ms,
    )

    runner, _site, bound_port = await start_server(
        manager,
        host=config.bind_host,
        port=config.port,
        manage_lifecycle=True,
    )
    LOGGER.info(
        "Cathode sidecar listening on http://%s:%d (TV %s:%d)",
        config.bind_host,
        bound_port,
        config.tv_host,
        config.api_port,
    )

    shutdown_event = stop_event or asyncio.Event()
    loop = asyncio.get_running_loop()
    installed_signals: list[int] = []
    if stop_event is None:
        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                loop.add_signal_handler(sig, shutdown_event.set)
                installed_signals.append(sig)
            except (NotImplementedError, RuntimeError):
                pass

    try:
        await shutdown_event.wait()
    finally:
        for sig in installed_signals:
            try:
                loop.remove_signal_handler(sig)
            except (NotImplementedError, RuntimeError):
                pass
        await runner.cleanup()

    return 0


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    logging.basicConfig(
        level=getattr(logging, args.log_level, logging.INFO),
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )
    try:
        if args.command == "pair":
            return asyncio.run(run_pair(args))
        if args.command == "serve":
            return asyncio.run(run_serve(args))
    except KeyboardInterrupt:
        return 130
    return 2


if __name__ == "__main__":
    sys.exit(main())
