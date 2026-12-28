"""Hardware-free tests for the pairing and serve CLI."""

from __future__ import annotations

import asyncio
import stat
from typing import TYPE_CHECKING, Any

from androidtvremote2 import CannotConnect, InvalidAuth

from cathode_sidecar.certs import ensure_cert_pair
from cathode_sidecar.cli import build_parser, run_pair, run_serve

if TYPE_CHECKING:
    from pathlib import Path


class FakePairingRemote:
    """Mock AndroidTVRemote for testing CLI pairing without hardware."""

    def __init__(self, *, start_error: Exception | None = None, finish_error: Exception | None = None) -> None:
        self.start_error = start_error
        self.finish_error = finish_error
        self.started = False
        self.finished_pin: str | None = None
        self.disconnected = False
        self.init_kwargs: dict[str, Any] = {}

    async def async_get_name_and_mac(self) -> tuple[str, str]:
        return ("Onn 4K Pro", "AA:BB:CC:DD:EE:FF")

    async def async_start_pairing(self) -> None:
        if self.start_error is not None:
            raise self.start_error
        self.started = True

    async def async_finish_pairing(self, pin: str) -> None:
        if self.finish_error is not None:
            raise self.finish_error
        self.finished_pin = pin

    def disconnect(self) -> None:
        self.disconnected = True


async def test_cli_pair_success_creates_private_certs_and_retries_bad_format(
    tmp_path: Path,
) -> None:
    cert_dir = tmp_path / "certs"
    fake = FakePairingRemote()

    def factory(**kwargs: Any) -> FakePairingRemote:
        fake.init_kwargs = kwargs
        return fake

    inputs = iter(["nothex", "a1b2c3"])
    output: list[str] = []

    args = build_parser().parse_args(
        ["pair", "--host", "192.0.2.10", "--cert-dir", str(cert_dir), "--client-name", "Cathode"]
    )
    code = await run_pair(
        args,
        remote_factory=factory,
        input_fn=lambda _prompt: next(inputs),
        output_fn=output.append,
    )

    assert code == 0
    assert fake.started is True
    assert fake.finished_pin == "A1B2C3"
    assert fake.disconnected is True

    cert_file = cert_dir / "client.crt"
    key_file = cert_dir / "client.key"
    assert cert_file.is_file()
    assert key_file.is_file()
    assert stat.S_IMODE(cert_dir.stat().st_mode) == 0o700
    assert stat.S_IMODE(cert_file.stat().st_mode) == 0o600
    assert stat.S_IMODE(key_file.stat().st_mode) == 0o600

    joined = "\n".join(output)
    assert "Onn 4K Pro" in joined
    assert "Pairing succeeded!" in joined
    assert "PRIVATE KEY" not in joined


async def test_cli_pair_error_paths(tmp_path: Path) -> None:
    # Missing host
    out_missing: list[str] = []
    args_missing = build_parser().parse_args(["pair", "--cert-dir", str(tmp_path / "c1")])
    assert await run_pair(args_missing, output_fn=out_missing.append) == 2

    # CannotConnect
    fake_conn = FakePairingRemote(start_error=CannotConnect("unreachable"))
    out_conn: list[str] = []
    args_conn = build_parser().parse_args(
        ["pair", "--host", "192.0.2.10", "--cert-dir", str(tmp_path / "c2")]
    )
    code = await run_pair(
        args_conn,
        remote_factory=lambda **_kw: fake_conn,
        input_fn=lambda _p: "A1B2C3",
        output_fn=out_conn.append,
    )
    assert code == 1
    assert fake_conn.disconnected is True

    # InvalidAuth from TV
    fake_auth = FakePairingRemote(finish_error=InvalidAuth("wrong pin"))
    out_auth: list[str] = []
    args_auth = build_parser().parse_args(
        ["pair", "--host", "192.0.2.10", "--cert-dir", str(tmp_path / "c3")]
    )
    code = await run_pair(
        args_auth,
        remote_factory=lambda **_kw: fake_auth,
        input_fn=lambda _p: "A1B2C3",
        output_fn=out_auth.append,
    )
    assert code == 1
    assert fake_auth.disconnected is True


async def test_cli_serve_rejects_non_loopback_and_missing_certs(tmp_path: Path) -> None:
    cert_dir = tmp_path / "certs"
    ensure_cert_pair(cert_dir / "client.crt", cert_dir / "client.key", "Cathode")

    # Refuse 0.0.0.0 bind
    out_bind: list[str] = []
    args_bind = build_parser().parse_args(
        ["serve", "--host", "192.0.2.10", "--bind", "0.0.0.0", "--cert-dir", str(cert_dir)]
    )
    assert await run_serve(args_bind, output_fn=out_bind.append) == 2
    assert any("127.0.0.1" in line for line in out_bind)

    # Refuse missing certs
    out_missing: list[str] = []
    args_missing = build_parser().parse_args(
        ["serve", "--host", "192.0.2.10", "--cert-dir", str(tmp_path / "missing")]
    )
    assert await run_serve(args_missing, output_fn=out_missing.append) == 2
    assert any("pair" in line for line in out_missing)

    # Clean start + immediate shutdown on valid 127.0.0.1 config (no live TV required)
    stop_event = asyncio.Event()
    stop_event.set()
    args_ok = build_parser().parse_args(
        [
            "serve",
            "--host",
            "192.0.2.10",
            "--bind",
            "127.0.0.1",
            "--port",
            "18788",
            "--cert-dir",
            str(cert_dir),
            "--connect-timeout",
            "0.2",
        ]
    )
    assert await run_serve(args_ok, stop_event=stop_event) == 0
