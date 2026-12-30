"""Hardware-free integration tests for Cathode single-binary native Remote v2.

Builds a real temporary loopback TLS Mock Android TV (Polo v2 pairing + Remote v2
control) using `cryptography`, OpenSSL 3 (`libssl.so.3`/`libcrypto.so.3`) for mTLS
client-certificate capture/verification, and the pinned `androidtvremote2` (0.3.3)
protobuf definitions. No real TV, no non-loopback network, no real credentials, and
no Python sidecar are used.
"""

from __future__ import annotations

import asyncio
import base64
from concurrent.futures import ThreadPoolExecutor
import ctypes
import ctypes.util
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
import hashlib
import hmac
import json
import os
from pathlib import Path
import queue
import secrets
import select
import socket
import sqlite3
import stat
import subprocess
import tempfile
import threading
import time
from typing import Any, Callable
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from androidtvremote2 import AndroidTVRemote, InvalidAuth
from androidtvremote2.certificate_generator import generate_selfsigned_cert
from androidtvremote2.polo_pb2 import Options, OuterMessage
from androidtvremote2.remote import Feature, RemoteProtocol
from androidtvremote2.remotemessage_pb2 import (
    RemoteAppInfo,
    RemoteDeviceInfo,
    RemoteDirection,
    RemoteImeBatchEdit,
    RemoteKeyCode,
    RemoteMessage,
    RemoteTextFieldStatus,
)
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID
from google.protobuf.internal.decoder import _DecodeVarint
from google.protobuf.internal.encoder import _EncodeVarint
from google.protobuf.message import DecodeError
import pytest

CATHODE_BIN = Path(os.environ.get("CATHODE_BIN", "build/cathode")).resolve()
LOOPBACK = "127.0.0.1"

SSL_FILETYPE_PEM = 1
SSL_VERIFY_NONE = 0x00
SSL_VERIFY_PEER = 0x01
SSL_VERIFY_FAIL_IF_NO_PEER_CERT = 0x02
SSL_ERROR_WANT_READ = 2
SSL_ERROR_WANT_WRITE = 3
SSL_ERROR_ZERO_RETURN = 6

FULL_SERVER_FEATURES = (
    Feature.PING
    | Feature.KEY
    | Feature.IME
    | Feature.VOICE
    | Feature.POWER
    | Feature.VOLUME
    | Feature.APP_LINK
)
REQUIRED_CLIENT_FEATURES = (
    Feature.PING
    | Feature.KEY
    | Feature.IME
    | Feature.POWER
    | Feature.VOLUME
    | Feature.APP_LINK
)

VERIFY_CALLBACK_TYPE = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_int, ctypes.c_void_p)


# ---------------------------------------------------------------------------
# OpenSSL 3 ctypes bindings (public C API only) for loopback mTLS mock TV
# ---------------------------------------------------------------------------


class _OpenSSLBindings:
    """Minimal bindings to OpenSSL 3 for server-side mTLS with self-signed peers."""

    def __init__(self) -> None:
        ssl_name = ctypes.util.find_library("ssl") or "libssl.so.3"
        crypto_name = ctypes.util.find_library("crypto") or "libcrypto.so.3"
        self.ssl = ctypes.CDLL(ssl_name)
        self.crypto = ctypes.CDLL(crypto_name)

        self.ssl.TLS_server_method.argtypes = []
        self.ssl.TLS_server_method.restype = ctypes.c_void_p

        self.ssl.SSL_CTX_new.argtypes = [ctypes.c_void_p]
        self.ssl.SSL_CTX_new.restype = ctypes.c_void_p

        self.ssl.SSL_CTX_free.argtypes = [ctypes.c_void_p]
        self.ssl.SSL_CTX_free.restype = None

        self.ssl.SSL_CTX_use_certificate_chain_file.argtypes = [ctypes.c_void_p, ctypes.c_char_p]
        self.ssl.SSL_CTX_use_certificate_chain_file.restype = ctypes.c_int

        self.ssl.SSL_CTX_use_PrivateKey_file.argtypes = [
            ctypes.c_void_p,
            ctypes.c_char_p,
            ctypes.c_int,
        ]
        self.ssl.SSL_CTX_use_PrivateKey_file.restype = ctypes.c_int

        self.ssl.SSL_CTX_check_private_key.argtypes = [ctypes.c_void_p]
        self.ssl.SSL_CTX_check_private_key.restype = ctypes.c_int

        self.ssl.SSL_CTX_set_verify.argtypes = [
            ctypes.c_void_p,
            ctypes.c_int,
            VERIFY_CALLBACK_TYPE,
        ]
        self.ssl.SSL_CTX_set_verify.restype = None

        self.ssl.SSL_new.argtypes = [ctypes.c_void_p]
        self.ssl.SSL_new.restype = ctypes.c_void_p

        self.ssl.SSL_free.argtypes = [ctypes.c_void_p]
        self.ssl.SSL_free.restype = None

        self.ssl.SSL_set_fd.argtypes = [ctypes.c_void_p, ctypes.c_int]
        self.ssl.SSL_set_fd.restype = ctypes.c_int

        self.ssl.SSL_accept.argtypes = [ctypes.c_void_p]
        self.ssl.SSL_accept.restype = ctypes.c_int

        self.ssl.SSL_read.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int]
        self.ssl.SSL_read.restype = ctypes.c_int

        self.ssl.SSL_write.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int]
        self.ssl.SSL_write.restype = ctypes.c_int

        self.ssl.SSL_pending.argtypes = [ctypes.c_void_p]
        self.ssl.SSL_pending.restype = ctypes.c_int

        self.ssl.SSL_shutdown.argtypes = [ctypes.c_void_p]
        self.ssl.SSL_shutdown.restype = ctypes.c_int

        self.ssl.SSL_get_error.argtypes = [ctypes.c_void_p, ctypes.c_int]
        self.ssl.SSL_get_error.restype = ctypes.c_int

        self.ssl.SSL_get1_peer_certificate.argtypes = [ctypes.c_void_p]
        self.ssl.SSL_get1_peer_certificate.restype = ctypes.c_void_p

        self.crypto.X509_free.argtypes = [ctypes.c_void_p]
        self.crypto.X509_free.restype = None

        self.crypto.X509_STORE_CTX_get_current_cert.argtypes = [ctypes.c_void_p]
        self.crypto.X509_STORE_CTX_get_current_cert.restype = ctypes.c_void_p

        self.crypto.X509_STORE_CTX_get_error_depth.argtypes = [ctypes.c_void_p]
        self.crypto.X509_STORE_CTX_get_error_depth.restype = ctypes.c_int

        self.crypto.i2d_X509.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
        self.crypto.i2d_X509.restype = ctypes.c_int

        self.crypto.ERR_get_error.argtypes = []
        self.crypto.ERR_get_error.restype = ctypes.c_ulong

        self.crypto.ERR_error_string_n.argtypes = [ctypes.c_ulong, ctypes.c_char_p, ctypes.c_size_t]
        self.crypto.ERR_error_string_n.restype = None

    def x509_to_der(self, x509_ptr: int) -> bytes:
        length = self.crypto.i2d_X509(x509_ptr, None)
        if length <= 0:
            raise RuntimeError("i2d_X509 failed to compute certificate length")
        buf = (ctypes.c_ubyte * length)()
        out_ptr = ctypes.c_void_p(ctypes.addressof(buf))
        written = self.crypto.i2d_X509(x509_ptr, ctypes.byref(out_ptr))
        if written != length:
            raise RuntimeError(f"i2d_X509 wrote {written} bytes, expected {length}")
        return bytes(buf)

    def drain_error_string(self) -> str:
        messages: list[str] = []
        buf = ctypes.create_string_buffer(256)
        while True:
            code = self.crypto.ERR_get_error()
            if code == 0:
                break
            self.crypto.ERR_error_string_n(code, buf, len(buf))
            messages.append(buf.value.decode("ascii", errors="replace"))
        return "; ".join(messages) or "unknown OpenSSL error"


_OPENSSL = _OpenSSLBindings()


class _TLSServerContext:
    """Owns an OpenSSL SSL_CTX and keeps its verify callback alive."""

    def __init__(
        self,
        cert_path: Path,
        key_path: Path,
        verify_fn: Callable[[bytes], bool],
    ) -> None:
        ctx = _OPENSSL.ssl.SSL_CTX_new(_OPENSSL.ssl.TLS_server_method())
        if not ctx:
            raise RuntimeError(f"SSL_CTX_new failed: {_OPENSSL.drain_error_string()}")
        self.ctx: int | None = ctx
        self._verify_fn = verify_fn
        self._cb = VERIFY_CALLBACK_TYPE(self._on_verify)

        if _OPENSSL.ssl.SSL_CTX_use_certificate_chain_file(ctx, os.fsencode(cert_path)) != 1:
            self.free()
            raise RuntimeError(f"load server cert failed: {_OPENSSL.drain_error_string()}")
        if _OPENSSL.ssl.SSL_CTX_use_PrivateKey_file(ctx, os.fsencode(key_path), SSL_FILETYPE_PEM) != 1:
            self.free()
            raise RuntimeError(f"load server key failed: {_OPENSSL.drain_error_string()}")
        if _OPENSSL.ssl.SSL_CTX_check_private_key(ctx) != 1:
            self.free()
            raise RuntimeError(f"check server key failed: {_OPENSSL.drain_error_string()}")

        _OPENSSL.ssl.SSL_CTX_set_verify(
            ctx,
            SSL_VERIFY_PEER | SSL_VERIFY_FAIL_IF_NO_PEER_CERT,
            self._cb,
        )

    def _on_verify(self, _preverify_ok: int, store_ctx: int) -> int:
        try:
            depth = _OPENSSL.crypto.X509_STORE_CTX_get_error_depth(store_ctx)
            if depth != 0:
                return 1
            cert_ptr = _OPENSSL.crypto.X509_STORE_CTX_get_current_cert(store_ctx)
            if not cert_ptr:
                return 0
            der = _OPENSSL.x509_to_der(cert_ptr)
            return 1 if self._verify_fn(der) else 0
        except Exception:
            return 0

    def free(self) -> None:
        if self.ctx is not None:
            _OPENSSL.ssl.SSL_CTX_free(self.ctx)
            self.ctx = None


class _TLSServerConnection:
    """Non-blocking single-owner OpenSSL server connection with bounded timeouts."""

    def __init__(self, sock: socket.socket, ctx: _TLSServerContext) -> None:
        assert ctx.ctx is not None
        self.sock = sock
        self.sock.setblocking(False)
        self.ssl_ptr: int | None = _OPENSSL.ssl.SSL_new(ctx.ctx)
        if not self.ssl_ptr:
            raise RuntimeError(f"SSL_new failed: {_OPENSSL.drain_error_string()}")
        if _OPENSSL.ssl.SSL_set_fd(self.ssl_ptr, sock.fileno()) != 1:
            self.close()
            raise RuntimeError(f"SSL_set_fd failed: {_OPENSSL.drain_error_string()}")
        self.peer_der: bytes | None = None
        self._closed = False

    def accept(self, stop_event: threading.Event, timeout: float = 3.0) -> bool:
        assert self.ssl_ptr is not None
        deadline = time.monotonic() + timeout
        while not stop_event.is_set():
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return False
            rc = _OPENSSL.ssl.SSL_accept(self.ssl_ptr)
            if rc == 1:
                peer_ptr = _OPENSSL.ssl.SSL_get1_peer_certificate(self.ssl_ptr)
                if not peer_ptr:
                    return False
                try:
                    self.peer_der = _OPENSSL.x509_to_der(peer_ptr)
                finally:
                    _OPENSSL.crypto.X509_free(peer_ptr)
                return True
            err = _OPENSSL.ssl.SSL_get_error(self.ssl_ptr, rc)
            step = min(remaining, 0.05)
            if err == SSL_ERROR_WANT_READ:
                select.select([self.sock], [], [], step)
            elif err == SSL_ERROR_WANT_WRITE:
                select.select([], [self.sock], [], step)
            else:
                _OPENSSL.drain_error_string()
                return False
        return False

    def write_all(self, data: bytes, stop_event: threading.Event, timeout: float = 3.0) -> bool:
        if self._closed or self.ssl_ptr is None:
            return False
        deadline = time.monotonic() + timeout
        view = data
        while view and not stop_event.is_set():
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return False
            rc = _OPENSSL.ssl.SSL_write(self.ssl_ptr, view, len(view))
            if rc > 0:
                view = view[rc:]
                continue
            err = _OPENSSL.ssl.SSL_get_error(self.ssl_ptr, rc)
            step = min(remaining, 0.05)
            if err == SSL_ERROR_WANT_READ:
                select.select([self.sock], [], [], step)
            elif err == SSL_ERROR_WANT_WRITE:
                select.select([], [self.sock], [], step)
            else:
                _OPENSSL.drain_error_string()
                return False
        return not view

    def read_available(self) -> tuple[bytes, bool]:
        """Drain immediately readable TLS bytes. Returns (data, closed)."""
        if self._closed or self.ssl_ptr is None:
            return b"", True
        chunks: list[bytes] = []
        buf = ctypes.create_string_buffer(8192)
        while True:
            rc = _OPENSSL.ssl.SSL_read(self.ssl_ptr, buf, len(buf))
            if rc > 0:
                chunks.append(buf.raw[:rc])
                if _OPENSSL.ssl.SSL_pending(self.ssl_ptr) > 0:
                    continue
                continue
            err = _OPENSSL.ssl.SSL_get_error(self.ssl_ptr, rc)
            if err in (SSL_ERROR_WANT_READ, SSL_ERROR_WANT_WRITE):
                return b"".join(chunks), False
            if err == SSL_ERROR_ZERO_RETURN or rc == 0:
                return b"".join(chunks), True
            _OPENSSL.drain_error_string()
            return b"".join(chunks), True

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        if self.ssl_ptr is not None:
            try:
                _OPENSSL.ssl.SSL_shutdown(self.ssl_ptr)
            except Exception:
                pass
            _OPENSSL.ssl.SSL_free(self.ssl_ptr)
            self.ssl_ptr = None
        try:
            self.sock.close()
        except OSError:
            pass


# ---------------------------------------------------------------------------
# Certificate, Polo v2 crypto, and varint protobuf framing helpers
# ---------------------------------------------------------------------------


def _generate_tv_cert(common_name: str) -> tuple[bytes, bytes, x509.Certificate, bytes]:
    """Generate a temporary self-signed RSA-2048 X.509 cert for the mock TV."""
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common_name)])
    now = datetime.now(timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=5))
        .not_valid_after(now + timedelta(days=30))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=False)
        .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost")]), critical=False)
        .sign(key, hashes.SHA256())
    )
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.TraditionalOpenSSL,
        serialization.NoEncryption(),
    )
    cert_der = cert.public_bytes(serialization.Encoding.DER)
    return cert_pem, key_pem, cert, cert_der


def _int_to_bytes(value: int) -> bytes:
    return value.to_bytes((value.bit_length() + 7) // 8, "big")


def _rsa_modulus_exponent(cert: x509.Certificate) -> tuple[int, int]:
    pub = cert.public_key()
    assert isinstance(pub, rsa.RSAPublicKey)
    nums = pub.public_numbers()
    return nums.n, nums.e


def compute_polo_pin_and_secret(
    client_cert_der: bytes,
    server_cert_der: bytes,
    nonce: bytes | None = None,
) -> tuple[str, bytes, bytes]:
    """Compute a valid Polo v2 6-hex PIN and its 32-byte SHA-256 secret."""
    if nonce is None:
        nonce = secrets.token_bytes(2)
    assert len(nonce) == 2
    client_cert = x509.load_der_x509_certificate(client_cert_der)
    server_cert = x509.load_der_x509_certificate(server_cert_der)
    c_mod, c_exp = _rsa_modulus_exponent(client_cert)
    s_mod, s_exp = _rsa_modulus_exponent(server_cert)

    digest = hashlib.sha256(
        _int_to_bytes(c_mod)
        + _int_to_bytes(c_exp)
        + _int_to_bytes(s_mod)
        + _int_to_bytes(s_exp)
        + nonce
    ).digest()
    pin = f"{digest[0]:02X}{nonce.hex().upper()}"
    return pin, digest, nonce


def encode_varint_frame(msg: Any) -> bytes:
    payload = msg.SerializeToString()
    parts: list[bytes] = []
    _EncodeVarint(parts.append, len(payload))
    parts.append(payload)
    return b"".join(parts)


def pop_one_varint_frame(buf: bytearray) -> bytes | None:
    if not buf:
        return None
    try:
        msg_len, pos = _DecodeVarint(buf, 0)
    except IndexError:
        return None
    except DecodeError as exc:
        raise ValueError(f"corrupt protobuf frame length varint: {exc}") from exc
    end = pos + msg_len
    if len(buf) < end:
        return None
    raw = bytes(buf[pos:end])
    del buf[:end]
    return raw


def pop_varint_frames(buf: bytearray) -> list[bytes]:
    frames: list[bytes] = []
    while True:
        frame = pop_one_varint_frame(buf)
        if frame is None:
            break
        frames.append(frame)
    return frames


def _polo_ok() -> OuterMessage:
    msg = OuterMessage()
    msg.protocol_version = 2
    msg.status = OuterMessage.Status.STATUS_OK
    return msg


# ---------------------------------------------------------------------------
# Reference protobuf capture directly from androidtvremote2 0.3.3
# ---------------------------------------------------------------------------


class _MemoryTransport:
    """Minimal asyncio.Transport double to capture raw wire frames from androidtvremote2."""

    def __init__(self, peer_der: bytes | None = None) -> None:
        self.written = bytearray()
        self._closing = False
        self._peer_der = peer_der

    def write(self, data: bytes) -> None:
        self.written.extend(data)

    def is_closing(self) -> bool:
        return self._closing

    def close(self) -> None:
        self._closing = True

    def get_extra_info(self, name: str, default: Any = None) -> Any:
        if name == "peername":
            return (LOOPBACK, 0)
        if name == "ssl_object" and self._peer_der is not None:
            peer_der = self._peer_der

            class _FakeSSLObj:
                def getpeercert(self, binary_form: bool = False) -> bytes:
                    assert binary_form
                    return peer_der

            return _FakeSSLObj()
        return default

    def pop_remote_messages(self) -> list[RemoteMessage]:
        out: list[RemoteMessage] = []
        for raw in pop_varint_frames(self.written):
            msg = RemoteMessage()
            msg.ParseFromString(raw)
            out.append(msg)
        return out

    def pop_outer_messages(self) -> list[OuterMessage]:
        out: list[OuterMessage] = []
        for raw in pop_varint_frames(self.written):
            msg = OuterMessage()
            msg.ParseFromString(raw)
            out.append(msg)
        return out


def build_reference_remote_messages(
    *,
    server_features: int,
    ping_val: int,
    ime_counter: int,
    ime_field_counter: int,
    launch_package: str,
    launch_url: str,
    keys: list[str],
    text: str,
) -> dict[str, Any]:
    """Generate ground-truth RemoteMessage protobufs using androidtvremote2 0.3.3."""

    async def _run() -> dict[str, Any]:
        loop = asyncio.get_running_loop()
        on_lost: asyncio.Future[Exception | None] = loop.create_future()
        on_started: asyncio.Future[bool] = loop.create_future()
        proto = RemoteProtocol(
            on_con_lost=on_lost,
            on_remote_started=on_started,
            on_is_on_updated=lambda _on: None,
            on_current_app_updated=lambda _app: None,
            on_volume_info_updated=lambda _vol: None,
            loop=loop,
            enable_ime=True,
            enable_voice=False,
        )
        transport = _MemoryTransport()
        proto.connection_made(transport)  # type: ignore[arg-type]
        try:
            srv_cfg = RemoteMessage()
            srv_cfg.remote_configure.code1 = server_features
            srv_cfg.remote_configure.device_info.vendor = "MockVendor"
            srv_cfg.remote_configure.device_info.model = "MockTV"
            srv_cfg.remote_configure.device_info.app_version = "5.2"
            proto.data_received(encode_varint_frame(srv_cfg))
            cfg_replies = transport.pop_remote_messages()
            assert len(cfg_replies) == 1

            srv_active = RemoteMessage()
            srv_active.remote_set_active.active = cfg_replies[0].remote_configure.code1
            proto.data_received(encode_varint_frame(srv_active))
            active_replies = transport.pop_remote_messages()
            assert len(active_replies) == 1

            ping_req = RemoteMessage()
            ping_req.remote_ping_request.val1 = ping_val
            proto.data_received(encode_varint_frame(ping_req))
            ping_replies = transport.pop_remote_messages()
            assert len(ping_replies) == 1

            ime_inject = RemoteMessage()
            ime_inject.remote_ime_key_inject.app_info.counter = ime_counter
            ime_inject.remote_ime_key_inject.app_info.app_package = "com.example.ref"
            ime_inject.remote_ime_key_inject.text_field_status.counter_field = ime_field_counter
            proto.data_received(encode_varint_frame(ime_inject))

            proto.send_launch_app_command(f"market://launch?id={launch_package}")
            proto.send_launch_app_command(launch_url)
            for k in keys:
                proto.send_key_command(k)
            proto.send_text(text)
            proto.send_key_command("KEYCODE_ENTER")
            cmd_msgs = transport.pop_remote_messages()
            return {
                "configure": cfg_replies[0],
                "set_active": active_replies[0],
                "ping_response": ping_replies[0],
                "launch_package": cmd_msgs[0],
                "launch_url": cmd_msgs[1],
                "keys": cmd_msgs[2 : 2 + len(keys)],
                "text": cmd_msgs[2 + len(keys)],
                "submit_enter": cmd_msgs[3 + len(keys)],
            }
        finally:
            proto.close()

    return asyncio.run(_run())


# ---------------------------------------------------------------------------
# Dual-port Loopback TLS Mock Android TV (Polo v2 + Remote v2)
# ---------------------------------------------------------------------------


@dataclass
class PairSessionRecord:
    session_index: int
    client_cert_der: bytes
    server_cert_der: bytes
    pin: str
    expected_secret: bytes
    nonce: bytes
    received_messages: list[OuterMessage] = field(default_factory=list)
    config_ack_sent: threading.Event = field(default_factory=threading.Event)
    finished: threading.Event = field(default_factory=threading.Event)
    paired_ok: bool = False
    error: str | None = None


@dataclass
class ApiSessionRecord:
    session_index: int
    client_cert_der: bytes
    server_cert_der: bytes
    server_features: int
    received_messages: list[RemoteMessage] = field(default_factory=list)
    ready: threading.Event = field(default_factory=threading.Event)
    closed: threading.Event = field(default_factory=threading.Event)
    client_configure: RemoteMessage | None = None
    client_set_active: RemoteMessage | None = None
    _outbound: queue.Queue[bytes | None] = field(default_factory=queue.Queue)
    _wake_r: socket.socket | None = None
    _wake_w: socket.socket | None = None
    _lock: threading.Lock = field(default_factory=threading.Lock)
    _msg_cond: threading.Condition = field(default_factory=threading.Condition)

    def send_message(self, msg: RemoteMessage) -> None:
        self._outbound.put(encode_varint_frame(msg))
        self._poke()

    def send_raw(self, data: bytes) -> None:
        self._outbound.put(data)
        self._poke()

    def drop(self) -> None:
        self._outbound.put(None)
        self._poke()

    def _poke(self) -> None:
        with self._lock:
            wake_w = self._wake_w
        if wake_w is not None:
            try:
                wake_w.send(b"\x01")
            except OSError:
                pass

    def record_message(self, msg: RemoteMessage) -> None:
        with self._msg_cond:
            self.received_messages.append(msg)
            self._msg_cond.notify_all()

    def wait_for_messages(
        self,
        predicate: Callable[[list[RemoteMessage]], bool],
        timeout: float = 5.0,
    ) -> list[RemoteMessage]:
        deadline = time.monotonic() + timeout
        with self._msg_cond:
            while True:
                snapshot = list(self.received_messages)
                if predicate(snapshot):
                    return snapshot
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError(
                        f"Timed out waiting for RemoteMessage condition; received {len(snapshot)} msgs: "
                        f"{[str(m).strip() for m in snapshot]}"
                    )
                self._msg_cond.wait(timeout=min(remaining, 0.1))


class MockAndroidTV:
    """Real loopback TLS mock Android TV implementing Polo v2 + Remote v2."""

    def __init__(
        self,
        *,
        server_features: int = int(FULL_SERVER_FEATURES),
        initial_power: bool = True,
        initial_app: str = "com.google.android.tvlauncher",
        initial_volume: int = 12,
        initial_volume_max: int = 25,
        initial_muted: bool = False,
        initial_ime_counter: int = 7,
        initial_ime_field_counter: int = 3,
        coalesce_initial_state: bool = False,
    ) -> None:
        self.server_features = server_features
        self.initial_power = initial_power
        self.initial_app = initial_app
        self.initial_volume = initial_volume
        self.initial_volume_max = initial_volume_max
        self.initial_muted = initial_muted
        self.initial_ime_counter = initial_ime_counter
        self.initial_ime_field_counter = initial_ime_field_counter
        self.coalesce_initial_state = coalesce_initial_state

        self._tmpdir = tempfile.TemporaryDirectory(prefix="cathode-mock-tv-")
        self._dir = Path(self._tmpdir.name)
        self._lock = threading.Lock()
        self._cond = threading.Condition(self._lock)
        self._stop = threading.Event()

        self._paired_client_ders: set[bytes] = set()
        self._old_ctxs: list[_TLSServerContext] = []
        self._cert_gen = 0
        self.server_cert_pem: bytes = b""
        self.server_cert_der: bytes = b""
        self._pair_ctx: _TLSServerContext
        self._api_ctx: _TLSServerContext
        self._install_new_server_cert("atvremote/mock/mock/Mock Android TV/00:11:22:33:44:55")

        self.pair_sessions: list[PairSessionRecord] = []
        self.api_sessions: list[ApiSessionRecord] = []
        self.api_accept_count = 0
        self.api_handshake_failures = 0
        self._threads: list[threading.Thread] = []

        self._pair_sock = socket.create_server((LOOPBACK, 0), backlog=16)
        self._pair_sock.settimeout(0.1)
        self.pair_port: int = self._pair_sock.getsockname()[1]

        self._api_sock = socket.create_server((LOOPBACK, 0), backlog=16)
        self._api_sock.settimeout(0.1)
        self.api_port: int = self._api_sock.getsockname()[1]

        self._pair_thread = threading.Thread(target=self._serve_pair, name="mock-tv-pair", daemon=True)
        self._api_thread = threading.Thread(target=self._serve_api, name="mock-tv-api", daemon=True)
        self._pair_thread.start()
        self._api_thread.start()

    @property
    def server_cert_sha256(self) -> bytes:
        with self._lock:
            return hashlib.sha256(self.server_cert_der).digest()

    @property
    def paired_client_ders(self) -> set[bytes]:
        with self._lock:
            return set(self._paired_client_ders)

    def add_paired_client_cert_pem(self, cert_pem: bytes) -> bytes:
        der = x509.load_pem_x509_certificate(cert_pem).public_bytes(serialization.Encoding.DER)
        with self._lock:
            self._paired_client_ders.add(der)
        return der

    def _install_new_server_cert(self, common_name: str) -> bytes:
        self._cert_gen += 1
        cert_pem, key_pem, _cert, cert_der = _generate_tv_cert(common_name)
        cert_path = self._dir / f"tv_{self._cert_gen}.crt"
        key_path = self._dir / f"tv_{self._cert_gen}.key"
        cert_path.write_bytes(cert_pem)
        key_path.write_bytes(key_pem)

        new_pair_ctx = _TLSServerContext(cert_path, key_path, verify_fn=lambda _der: True)
        new_api_ctx = _TLSServerContext(cert_path, key_path, verify_fn=self._is_paired_client)

        old_pair = getattr(self, "_pair_ctx", None)
        old_api = getattr(self, "_api_ctx", None)
        self.server_cert_pem = cert_pem
        self.server_cert_der = cert_der
        self._pair_ctx = new_pair_ctx
        self._api_ctx = new_api_ctx
        if old_pair is not None:
            self._old_ctxs.append(old_pair)
        if old_api is not None:
            self._old_ctxs.append(old_api)
        return cert_der

    def rotate_server_cert(self, *, drop_active: bool = True) -> bytes:
        """Rotate the mock TV server certificate to a brand new self-signed RSA keypair."""
        with self._lock:
            new_der = self._install_new_server_cert(
                f"atvremote/mock/mock/Rotated Mock TV {self._cert_gen}/00:11:22:33:44:66"
            )
            sessions = list(self.api_sessions)
        if drop_active:
            for sess in sessions:
                sess.drop()
        return new_der

    def _is_paired_client(self, client_der: bytes) -> bool:
        with self._lock:
            return client_der in self._paired_client_ders

    # -- Pairing server (Polo v2) ------------------------------------------

    def _serve_pair(self) -> None:
        while not self._stop.is_set():
            try:
                sock, _addr = self._pair_sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            t = threading.Thread(target=self._handle_pair_conn, args=(sock,), daemon=True)
            with self._lock:
                self._threads.append(t)
            t.start()

    def _read_one_outer(
        self,
        conn: _TLSServerConnection,
        buf: bytearray,
        timeout: float = 5.0,
    ) -> OuterMessage | None:
        deadline = time.monotonic() + timeout
        while not self._stop.is_set():
            frame = pop_one_varint_frame(buf)
            if frame is not None:
                msg = OuterMessage()
                msg.ParseFromString(frame)
                return msg
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return None
            rlist, _, _ = select.select([conn.sock], [], [], min(remaining, 0.05))
            if not rlist:
                continue
            data, closed = conn.read_available()
            if data:
                buf.extend(data)
            if closed and not buf:
                return None
        return None

    def _handle_pair_conn(self, sock: socket.socket) -> None:
        with self._lock:
            ctx = self._pair_ctx
            server_der = self.server_cert_der
        conn: _TLSServerConnection | None = None
        record: PairSessionRecord | None = None
        try:
            conn = _TLSServerConnection(sock, ctx)
            if not conn.accept(self._stop, timeout=5.0) or conn.peer_der is None:
                return

            buf = bytearray()
            req = self._read_one_outer(conn, buf, timeout=5.0)
            if req is None or not req.HasField("pairing_request"):
                return
            ack = _polo_ok()
            ack.pairing_request_ack.server_name = "Mock Android TV"
            if not conn.write_all(encode_varint_frame(ack), self._stop, timeout=3.0):
                return

            opt = self._read_one_outer(conn, buf, timeout=5.0)
            if opt is None or not opt.HasField("options"):
                return
            opt_reply = _polo_ok()
            opt_reply.options.preferred_role = Options.RoleType.ROLE_TYPE_OUTPUT
            enc = opt_reply.options.output_encodings.add()
            enc.type = Options.Encoding.ENCODING_TYPE_HEXADECIMAL
            enc.symbol_length = 6
            if not conn.write_all(encode_varint_frame(opt_reply), self._stop, timeout=3.0):
                return

            cfg = self._read_one_outer(conn, buf, timeout=5.0)
            if cfg is None or not cfg.HasField("configuration"):
                return

            pin, expected_secret, nonce = compute_polo_pin_and_secret(conn.peer_der, server_der)
            with self._cond:
                record = PairSessionRecord(
                    session_index=len(self.pair_sessions) + 1,
                    client_cert_der=conn.peer_der,
                    server_cert_der=server_der,
                    pin=pin,
                    expected_secret=expected_secret,
                    nonce=nonce,
                    received_messages=[req, opt, cfg],
                )
                self.pair_sessions.append(record)
                self._cond.notify_all()

            cfg_ack = _polo_ok()
            cfg_ack.configuration_ack.SetInParent()
            if not conn.write_all(encode_varint_frame(cfg_ack), self._stop, timeout=3.0):
                record.error = "failed writing configuration_ack"
                return
            record.config_ack_sent.set()
            with self._cond:
                self._cond.notify_all()

            sec = self._read_one_outer(conn, buf, timeout=5.0)
            if sec is None:
                record.error = "client closed before sending secret"
                return
            record.received_messages.append(sec)

            if not sec.HasField("secret") or not hmac.compare_digest(
                sec.secret.secret, expected_secret
            ):
                bad = OuterMessage()
                bad.protocol_version = 2
                bad.status = OuterMessage.Status.STATUS_BAD_SECRET
                conn.write_all(encode_varint_frame(bad), self._stop, timeout=2.0)
                record.error = "bad secret"
                return

            with self._lock:
                self._paired_client_ders.add(conn.peer_der)
            sec_ack = _polo_ok()
            sec_ack.secret_ack.secret = expected_secret
            if conn.write_all(encode_varint_frame(sec_ack), self._stop, timeout=3.0):
                record.paired_ok = True
        except Exception as exc:
            if record is not None:
                record.error = str(exc)
        finally:
            if record is not None:
                record.finished.set()
                with self._cond:
                    self._cond.notify_all()
            if conn is not None:
                conn.close()
            else:
                try:
                    sock.close()
                except OSError:
                    pass

    # -- Remote API server (Remote v2) -------------------------------------

    def _serve_api(self) -> None:
        while not self._stop.is_set():
            try:
                sock, _addr = self._api_sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            t = threading.Thread(target=self._handle_api_conn, args=(sock,), daemon=True)
            with self._lock:
                self._threads.append(t)
            t.start()

    def _handle_api_conn(self, sock: socket.socket) -> None:
        with self._cond:
            self.api_accept_count += 1
            ctx = self._api_ctx
            server_der = self.server_cert_der
            server_features = self.server_features
            self._cond.notify_all()

        conn: _TLSServerConnection | None = None
        record: ApiSessionRecord | None = None
        wake_r: socket.socket | None = None
        wake_w: socket.socket | None = None
        try:
            conn = _TLSServerConnection(sock, ctx)
            if not conn.accept(self._stop, timeout=3.0) or conn.peer_der is None:
                with self._cond:
                    self.api_handshake_failures += 1
                    self._cond.notify_all()
                return

            wake_r, wake_w = socket.socketpair()
            wake_r.setblocking(False)
            wake_w.setblocking(False)

            with self._cond:
                record = ApiSessionRecord(
                    session_index=len(self.api_sessions) + 1,
                    client_cert_der=conn.peer_der,
                    server_cert_der=server_der,
                    server_features=server_features,
                    _wake_r=wake_r,
                    _wake_w=wake_w,
                )
                self.api_sessions.append(record)
                self._cond.notify_all()

            # Step 1: server -> client remote_configure
            srv_cfg = RemoteMessage()
            srv_cfg.remote_configure.code1 = server_features
            srv_cfg.remote_configure.device_info.CopyFrom(
                RemoteDeviceInfo(
                    model="MockTV",
                    vendor="MockVendor",
                    unknown1=1,
                    unknown2="1",
                    package_name="com.google.android.tv.remote.service",
                    app_version="5.2.0",
                )
            )
            if not conn.write_all(encode_varint_frame(srv_cfg), self._stop, timeout=3.0):
                return

            buf = bytearray()
            negotiated_features = 0
            stage = "wait_configure"

            while not self._stop.is_set():
                # Drain queued server->client outbound messages
                dropped = False
                while True:
                    try:
                        item = record._outbound.get_nowait()
                    except queue.Empty:
                        break
                    if item is None:
                        dropped = True
                        break
                    if not conn.write_all(item, self._stop, timeout=3.0):
                        dropped = True
                        break
                if dropped:
                    break

                rlist, _, _ = select.select([conn.sock, wake_r], [], [], 0.05)
                if wake_r in rlist:
                    try:
                        wake_r.recv(4096)
                    except OSError:
                        pass
                if conn.sock not in rlist:
                    continue

                data, closed = conn.read_available()
                if data:
                    buf.extend(data)
                    for raw in pop_varint_frames(buf):
                        msg = RemoteMessage()
                        msg.ParseFromString(raw)
                        record.record_message(msg)

                        if stage == "wait_configure" and msg.HasField("remote_configure"):
                            record.client_configure = msg
                            negotiated_features = msg.remote_configure.code1 & server_features
                            srv_active = RemoteMessage()
                            srv_active.remote_set_active.active = negotiated_features
                            if not conn.write_all(
                                encode_varint_frame(srv_active), self._stop, timeout=3.0
                            ):
                                closed = True
                                break
                            stage = "wait_set_active"
                        elif stage == "wait_set_active" and msg.HasField("remote_set_active"):
                            record.client_set_active = msg
                            stage = "active"
                            if not self._send_initial_state(conn):
                                closed = True
                                break
                            record.ready.set()
                            with self._cond:
                                self._cond.notify_all()
                if closed:
                    break
        except Exception:
            pass
        finally:
            if record is not None:
                with record._lock:
                    record._wake_w = None
                    record._wake_r = None
                record.closed.set()
                with self._cond:
                    self._cond.notify_all()
            if conn is not None:
                conn.close()
            else:
                try:
                    sock.close()
                except OSError:
                    pass
            for s in (wake_r, wake_w):
                if s is not None:
                    try:
                        s.close()
                    except OSError:
                        pass

    def _send_initial_state(self, conn: _TLSServerConnection) -> bool:
        start_msg = RemoteMessage()
        start_msg.remote_start.started = self.initial_power

        vol_msg = RemoteMessage()
        vol_msg.remote_set_volume_level.volume_level = self.initial_volume
        vol_msg.remote_set_volume_level.volume_max = self.initial_volume_max
        vol_msg.remote_set_volume_level.volume_muted = self.initial_muted

        ime_msg = RemoteMessage()
        ime_msg.remote_ime_key_inject.app_info.counter = self.initial_ime_counter
        ime_msg.remote_ime_key_inject.app_info.app_package = self.initial_app
        ime_msg.remote_ime_key_inject.text_field_status.counter_field = (
            self.initial_ime_field_counter
        )

        frames = [
            encode_varint_frame(start_msg),
            encode_varint_frame(vol_msg),
            encode_varint_frame(ime_msg),
        ]
        if self.coalesce_initial_state:
            return conn.write_all(b"".join(frames), self._stop, timeout=3.0)
        return all(conn.write_all(frame, self._stop, timeout=3.0) for frame in frames)

    # -- Helper push & wait methods ----------------------------------------

    def wait_for_config_ack(
        self,
        *,
        min_session_index: int = 1,
        timeout: float = 5.0,
        abort_if: Callable[[], bool] | None = None,
    ) -> PairSessionRecord:
        deadline = time.monotonic() + timeout
        with self._cond:
            while True:
                if len(self.pair_sessions) >= min_session_index:
                    sess = self.pair_sessions[min_session_index - 1]
                    if sess.config_ack_sent.is_set() or sess.finished.is_set():
                        return sess
                if abort_if is not None and abort_if():
                    raise RuntimeError(
                        f"aborted waiting for pairing configuration_ack #{min_session_index}"
                    )
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError(
                        f"Timed out waiting for pairing configuration_ack #{min_session_index}"
                    )
                self._cond.wait(timeout=min(remaining, 0.05))

    def wait_for_api_ready(
        self,
        *,
        min_session_index: int = 1,
        timeout: float = 5.0,
    ) -> ApiSessionRecord:
        deadline = time.monotonic() + timeout
        with self._cond:
            while True:
                if len(self.api_sessions) >= min_session_index:
                    sess = self.api_sessions[min_session_index - 1]
                    if sess.ready.is_set():
                        return sess
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError(
                        f"Timed out waiting for Remote v2 session #{min_session_index} ready "
                        f"(accepts={self.api_accept_count}, failures={self.api_handshake_failures}, "
                        f"sessions={len(self.api_sessions)})"
                    )
                self._cond.wait(timeout=min(remaining, 0.05))

    def wait_for_api_accept(self, *, min_count: int, timeout: float = 5.0) -> int:
        deadline = time.monotonic() + timeout
        with self._cond:
            while True:
                if self.api_accept_count >= min_count:
                    return self.api_accept_count
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError(
                        f"Timed out waiting for {min_count} API TCP accepts (saw {self.api_accept_count})"
                    )
                self._cond.wait(timeout=min(remaining, 0.05))

    def send_ping(self, sess: ApiSessionRecord, val1: int, val2: int = 0) -> None:
        msg = RemoteMessage()
        msg.remote_ping_request.val1 = val1
        if val2:
            msg.remote_ping_request.val2 = val2
        sess.send_message(msg)

    def send_power(self, sess: ApiSessionRecord, started: bool) -> None:
        msg = RemoteMessage()
        msg.remote_start.started = started
        sess.send_message(msg)

    def send_volume(
        self,
        sess: ApiSessionRecord,
        *,
        level: int,
        volume_max: int = 25,
        muted: bool = False,
    ) -> None:
        msg = RemoteMessage()
        msg.remote_set_volume_level.volume_level = level
        msg.remote_set_volume_level.volume_max = volume_max
        msg.remote_set_volume_level.volume_muted = muted
        sess.send_message(msg)

    def send_ime_key_inject(
        self,
        sess: ApiSessionRecord,
        *,
        app_package: str,
        counter: int,
        field_counter: int,
    ) -> None:
        msg = RemoteMessage()
        msg.remote_ime_key_inject.app_info.CopyFrom(
            RemoteAppInfo(counter=counter, app_package=app_package)
        )
        msg.remote_ime_key_inject.text_field_status.CopyFrom(
            RemoteTextFieldStatus(counter_field=field_counter)
        )
        sess.send_message(msg)

    def send_ime_show_request(self, sess: ApiSessionRecord, *, field_counter: int) -> None:
        msg = RemoteMessage()
        msg.remote_ime_show_request.remote_text_field_status.CopyFrom(
            RemoteTextFieldStatus(counter_field=field_counter)
        )
        sess.send_message(msg)

    def send_ime_batch_edit(
        self,
        sess: ApiSessionRecord,
        *,
        ime_counter: int,
        field_counter: int,
    ) -> None:
        msg = RemoteMessage()
        msg.remote_ime_batch_edit.CopyFrom(
            RemoteImeBatchEdit(ime_counter=ime_counter, field_counter=field_counter)
        )
        sess.send_message(msg)

    def close(self) -> None:
        self._stop.set()
        for sess in list(self.api_sessions):
            sess.drop()
        for srv_sock in (self._pair_sock, self._api_sock):
            try:
                srv_sock.close()
            except OSError:
                pass
        self._pair_thread.join(timeout=2.0)
        self._api_thread.join(timeout=2.0)
        with self._lock:
            threads = list(self._threads)
        for t in threads:
            t.join(timeout=2.0)
        for ctx in [self._pair_ctx, self._api_ctx, *self._old_ctxs]:
            ctx.free()
        self._tmpdir.cleanup()

    def __enter__(self) -> MockAndroidTV:
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()


# ---------------------------------------------------------------------------
# Cathode single-binary subprocess & MCP client helpers
# ---------------------------------------------------------------------------


def _free_loopback_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind((LOOPBACK, 0))
        return int(s.getsockname()[1])


def _clean_env(tmp_home: Path, **overrides: str) -> dict[str, str]:
    env: dict[str, str] = {
        "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
        "HOME": str(tmp_home),
        "XDG_CONFIG_HOME": str(tmp_home / ".config"),
    }
    env.update(overrides)
    return env


def _run_cathode_pair(
    *,
    cert_dir: Path,
    mock_tv: MockAndroidTV,
    tmp_home: Path,
    pin_provider: Callable[[PairSessionRecord], str],
    session_index: int = 1,
    timeout: float = 8.0,
) -> tuple[subprocess.CompletedProcess[str], PairSessionRecord]:
    """Run `build/cathode pair`, feed 6-hex PIN to stdin after configuration_ack."""
    assert CATHODE_BIN.is_file(), f"Cathode binary not found at {CATHODE_BIN}"
    env = _clean_env(
        tmp_home,
        CATHODE_TV_HOST=LOOPBACK,
        CATHODE_PAIR_PORT=str(mock_tv.pair_port),
        CATHODE_API_PORT=str(mock_tv.api_port),
        CATHODE_CERT_DIR=str(cert_dir),
    )
    proc = subprocess.Popen(
        [str(CATHODE_BIN), "pair"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        env=env,
        text=True,
    )
    try:
        try:
            pair_sess = mock_tv.wait_for_config_ack(
                min_session_index=session_index,
                timeout=min(timeout, 5.0),
                abort_if=lambda: proc.poll() is not None,
            )
        except RuntimeError as exc:
            stdout, stderr = proc.communicate(timeout=2.0)
            raise RuntimeError(
                f"cathode pair exited early (rc={proc.returncode}) before configuration_ack: "
                f"stdout={stdout!r} stderr={stderr!r}"
            ) from exc
        pin = pin_provider(pair_sess)
        stdout, stderr = proc.communicate(input=f"{pin}\n", timeout=timeout)
        pair_sess.finished.wait(timeout=2.0)
        return (
            subprocess.CompletedProcess(proc.args, proc.returncode, stdout, stderr),
            pair_sess,
        )
    except BaseException:
        proc.kill()
        try:
            proc.communicate(timeout=2.0)
        except Exception:
            pass
        raise


class _CathodeGateway:
    """Exercise the default native transport with CATHODE_REMOTE_MODE unset."""

    def __init__(self, *, cert_dir: Path, mock_tv: MockAndroidTV, tmp_home: Path, **inspection: str) -> None:
        assert CATHODE_BIN.is_file(), f"Cathode binary not found at {CATHODE_BIN}"
        self.port = _free_loopback_port()
        self.token = secrets.token_hex(32)
        self.url = f"http://{LOOPBACK}:{self.port}/mcp"
        self._rpc_id = 0
        self.stderr_lines: list[str] = []

        env = _clean_env(
            tmp_home,
            CATHODE_TV_HOST=LOOPBACK,
            CATHODE_API_PORT=str(mock_tv.api_port),
            CATHODE_PAIR_PORT=str(mock_tv.pair_port),
            CATHODE_CERT_DIR=str(cert_dir),
            CATHODE_BIND=LOOPBACK,
            CATHODE_PORT=str(self.port),
            CATHODE_TOKEN=self.token,
            **inspection,
        )
        self.proc = subprocess.Popen(
            [str(CATHODE_BIN)],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            env=env,
            text=True,
        )
        self._stderr_thread = threading.Thread(target=self._drain_stderr, daemon=True)
        self._stderr_thread.start()
        try:
            self._wait_listening(timeout=5.0)
        except BaseException:
            self.close()
            raise

    def _drain_stderr(self) -> None:
        assert self.proc.stderr is not None
        try:
            for line in self.proc.stderr:
                self.stderr_lines.append(line.rstrip("\n"))
        except Exception:
            pass

    def _wait_listening(self, timeout: float = 5.0) -> None:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if self.proc.poll() is not None:
                self._stderr_thread.join(timeout=1.0)
                raise RuntimeError(
                    f"cathode exited early (rc={self.proc.returncode}): "
                    + "\n".join(self.stderr_lines)
                )
            try:
                with socket.create_connection((LOOPBACK, self.port), timeout=0.1):
                    return
            except OSError:
                time.sleep(0.02)
        raise TimeoutError(
            f"cathode did not listen on {LOOPBACK}:{self.port} within {timeout}s; "
            f"stderr={self.stderr_lines}"
        )

    def rpc(
        self,
        method: str,
        params: dict[str, Any] | None = None,
        *,
        timeout: float = 5.0,
        headers: dict[str, str] | None = None,
    ) -> Any:
        body: dict[str, Any] = {"jsonrpc": "2.0", "method": method, "params": params or {}}
        is_notification = method.startswith("notifications/")
        req_id: int | None = None
        if not is_notification:
            self._rpc_id += 1
            req_id = self._rpc_id
            body["id"] = req_id

        req_headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "Authorization": f"Bearer {self.token}",
        }
        if headers:
            req_headers.update(headers)
        request = Request(self.url, json.dumps(body).encode("utf-8"), req_headers)
        with urlopen(request, timeout=timeout) as resp:
            if is_notification:
                assert resp.status == 202
                return None
            payload = json.loads(resp.read().decode("utf-8"))
            assert payload["id"] == req_id
            assert "error" not in payload, payload
            return payload["result"]

    def initialize(self) -> dict[str, Any]:
        result = self.rpc(
            "initialize",
            {
                "protocolVersion": "2025-11-25",
                "capabilities": {},
                "clientInfo": {"name": "cathode-remote-test", "version": "1.0"},
            },
        )
        self.rpc("notifications/initialized")
        return result

    def tool(self, name: str, *, timeout: float = 5.0, **arguments: Any) -> dict[str, Any]:
        return self.rpc("tools/call", {"name": name, "arguments": arguments}, timeout=timeout)

    def tv_state(self, *, timeout: float = 4.0) -> dict[str, Any]:
        out = self.tool("tv_state", timeout=timeout)
        assert not out.get("isError"), out
        return out["structuredContent"]

    def tv_eval(self, code: str, *, timeout_ms: int = 5000, http_timeout: float = 8.0) -> dict[str, Any]:
        out = self.tool("tv_eval", code=code, timeout_ms=timeout_ms, timeout=http_timeout)
        assert not out.get("isError"), out
        return out["structuredContent"]

    def wait_state(
        self,
        predicate: Callable[[dict[str, Any]], bool],
        *,
        timeout: float = 5.0,
    ) -> dict[str, Any]:
        deadline = time.monotonic() + timeout
        last: dict[str, Any] = {}
        while True:
            last = self.tv_state()
            if predicate(last):
                return last
            if time.monotonic() >= deadline:
                raise TimeoutError(f"Timed out waiting for tv_state predicate; last={last!r}")
            time.sleep(0.03)

    def close(self) -> None:
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=3.0)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=2.0)
        self._stderr_thread.join(timeout=1.0)
        if self.proc.stderr is not None:
            try:
                self.proc.stderr.close()
            except OSError:
                pass

    def __enter__(self) -> _CathodeGateway:
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()


# ---------------------------------------------------------------------------
# Assertions comparing real wire protobuf fields against androidtvremote2 0.3.3
# ---------------------------------------------------------------------------


def _assert_pairing_messages_match_reference(
    pair_sess: PairSessionRecord,
    *,
    expect_secret: bool = True,
) -> None:
    """Compare Polo v2 pairing OuterMessages against androidtvremote2 0.3.3."""
    msgs = pair_sess.received_messages
    assert len(msgs) >= (4 if expect_secret else 3), f"Expected pairing messages, got {len(msgs)}"

    req, opt, cfg = msgs[0], msgs[1], msgs[2]
    assert req.protocol_version == 2
    assert req.status == OuterMessage.Status.STATUS_OK
    assert req.HasField("pairing_request")
    assert req.pairing_request.service_name == "atvremote"
    assert req.pairing_request.client_name != ""

    assert opt.protocol_version == 2
    assert opt.status == OuterMessage.Status.STATUS_OK
    assert opt.HasField("options")
    assert opt.options.preferred_role == Options.RoleType.ROLE_TYPE_INPUT
    assert any(
        enc.type == Options.Encoding.ENCODING_TYPE_HEXADECIMAL and enc.symbol_length == 6
        for enc in opt.options.input_encodings
    )

    assert cfg.protocol_version == 2
    assert cfg.status == OuterMessage.Status.STATUS_OK
    assert cfg.HasField("configuration")
    assert cfg.configuration.client_role == Options.RoleType.ROLE_TYPE_INPUT
    assert cfg.configuration.encoding.type == Options.Encoding.ENCODING_TYPE_HEXADECIMAL
    assert cfg.configuration.encoding.symbol_length == 6

    if expect_secret:
        sec = msgs[3]
        assert sec.protocol_version == 2
        assert sec.status == OuterMessage.Status.STATUS_OK
        assert sec.HasField("secret")
        assert len(sec.secret.secret) == 32


def _assert_private_mode(path: Path, expected_mode: int) -> None:
    st = path.stat()
    mode = stat.S_IMODE(st.st_mode)
    assert (mode & 0o077) == 0, f"{path} has group/other permissions: {oct(mode)}"
    assert mode == expected_mode, f"{path} mode is {oct(mode)}, expected {oct(expected_mode)}"


# ---------------------------------------------------------------------------
# Part 1: Fixture self-verification against pinned androidtvremote2 0.3.3
# ---------------------------------------------------------------------------


def test_mock_tv_fixture_matches_androidtvremote2_reference(tmp_path: Path) -> None:
    """Independently verify MockAndroidTV TLS, Polo v2, and Remote v2 against androidtvremote2 0.3.3."""
    cert_pem, key_pem = generate_selfsigned_cert("ReferenceClient")
    cert_file = tmp_path / "ref_client.crt"
    key_file = tmp_path / "ref_client.key"
    cert_file.write_bytes(cert_pem)
    key_file.write_bytes(key_pem)

    unpaired_cert_pem, unpaired_key_pem = generate_selfsigned_cert("UnpairedClient")
    unpaired_cert = tmp_path / "unpaired.crt"
    unpaired_key = tmp_path / "unpaired.key"
    unpaired_cert.write_bytes(unpaired_cert_pem)
    unpaired_key.write_bytes(unpaired_key_pem)

    with MockAndroidTV(
        server_features=int(FULL_SERVER_FEATURES),
        initial_power=True,
        initial_app="com.google.android.tvlauncher",
        initial_volume=15,
        initial_volume_max=30,
        initial_muted=False,
        initial_ime_counter=9,
        initial_ime_field_counter=4,
    ) as tv:
        async def _exercise() -> None:
            loop = asyncio.get_running_loop()

            # 1. Unpaired client must fail TLS mTLS auth on api_port
            unpaired = AndroidTVRemote(
                "UnpairedClient",
                str(unpaired_cert),
                str(unpaired_key),
                LOOPBACK,
                api_port=tv.api_port,
                pair_port=tv.pair_port,
                loop=loop,
            )
            with pytest.raises(InvalidAuth):
                await asyncio.wait_for(unpaired.async_connect(), timeout=4.0)
            unpaired.disconnect()

            # 2. Wrong check-byte PIN fails locally and does not pair
            remote = AndroidTVRemote(
                "ReferenceClient",
                str(cert_file),
                str(key_file),
                LOOPBACK,
                api_port=tv.api_port,
                pair_port=tv.pair_port,
                loop=loop,
            )
            await asyncio.wait_for(remote.async_start_pairing(), timeout=4.0)
            sess1 = await asyncio.to_thread(tv.wait_for_config_ack, min_session_index=1, timeout=4.0)
            bad_check_pin = f"{(int(sess1.pin[:2], 16) ^ 0xFF):02X}{sess1.pin[2:]}"
            with pytest.raises(InvalidAuth):
                await asyncio.wait_for(remote.async_finish_pairing(bad_check_pin), timeout=4.0)
            remote.disconnect()
            assert len(tv.paired_client_ders) == 0

            # 3. Wrong nonce with valid check byte reaches server and gets STATUS_BAD_SECRET
            await asyncio.wait_for(remote.async_start_pairing(), timeout=4.0)
            sess2 = await asyncio.to_thread(tv.wait_for_config_ack, min_session_index=2, timeout=4.0)
            alt_nonce = bytes([(sess2.nonce[0] ^ 0x01), sess2.nonce[1]])
            wrong_nonce_pin, _, _ = compute_polo_pin_and_secret(
                sess2.client_cert_der, sess2.server_cert_der, nonce=alt_nonce
            )
            with pytest.raises(Exception):
                await asyncio.wait_for(remote.async_finish_pairing(wrong_nonce_pin), timeout=4.0)
            remote.disconnect()
            await asyncio.to_thread(sess2.finished.wait, 2.0)
            assert not sess2.paired_ok
            assert len(tv.paired_client_ders) == 0

            # 4. Valid PIN completes Polo v2 pairing
            await asyncio.wait_for(remote.async_start_pairing(), timeout=4.0)
            sess3 = await asyncio.to_thread(tv.wait_for_config_ack, min_session_index=3, timeout=4.0)
            await asyncio.wait_for(remote.async_finish_pairing(sess3.pin), timeout=4.0)
            await asyncio.to_thread(sess3.finished.wait, 2.0)
            assert sess3.paired_ok
            _assert_pairing_messages_match_reference(sess3, expect_secret=True)

            # 5. Connect over mTLS to api_port and verify Remote v2 protocol flow
            await asyncio.wait_for(remote.async_connect(), timeout=4.0)
            api_sess = await asyncio.to_thread(tv.wait_for_api_ready, min_session_index=1, timeout=4.0)
            assert api_sess.client_configure is not None
            assert api_sess.client_configure.remote_configure.code1 == int(REQUIRED_CLIENT_FEATURES)
            assert api_sess.client_set_active is not None
            assert api_sess.client_set_active.remote_set_active.active == int(REQUIRED_CLIENT_FEATURES)

            # Ping / pong
            tv.send_ping(api_sess, val1=4242)
            msgs = await asyncio.to_thread(
                api_sess.wait_for_messages,
                lambda ms: any(m.HasField("remote_ping_response") for m in ms),
                3.0,
            )
            pong = next(m for m in msgs if m.HasField("remote_ping_response"))
            assert pong.remote_ping_response.val1 == 4242

            # State propagation (initial + updates)
            await asyncio.sleep(0.05)
            assert remote.is_on is True
            assert remote.current_app == "com.google.android.tvlauncher"
            assert remote.volume_info == {"level": 15, "max": 30, "muted": False}

            tv.send_power(api_sess, False)
            tv.send_volume(api_sess, level=8, volume_max=30, muted=True)
            tv.send_ime_key_inject(api_sess, app_package="com.netflix.ninja", counter=13, field_counter=5)
            tv.send_ime_show_request(api_sess, field_counter=17)
            await asyncio.sleep(0.05)
            assert remote.is_on is False
            assert remote.current_app == "com.netflix.ninja"
            assert remote.volume_info == {"level": 8, "max": 30, "muted": True}

            # Commands: launch, keys, text
            remote.send_launch_app_command("com.example.player")
            remote.send_launch_app_command("https://example.tv/watch/7")
            remote.send_key_command("KEYCODE_DPAD_RIGHT")
            remote.send_text("Severance")

            msgs = await asyncio.to_thread(
                api_sess.wait_for_messages,
                lambda ms: any(m.HasField("remote_ime_batch_edit") for m in ms),
                3.0,
            )
            launches = [
                m.remote_app_link_launch_request.app_link
                for m in msgs
                if m.HasField("remote_app_link_launch_request")
            ]
            assert launches == [
                "market://launch?id=com.example.player",
                "https://example.tv/watch/7",
            ]
            key_msgs = [m.remote_key_inject for m in msgs if m.HasField("remote_key_inject")]
            assert [(k.key_code, k.direction) for k in key_msgs] == [
                (RemoteKeyCode.KEYCODE_DPAD_RIGHT, RemoteDirection.SHORT)
            ]
            batch = next(m.remote_ime_batch_edit for m in msgs if m.HasField("remote_ime_batch_edit"))
            assert batch.ime_counter == 13
            assert batch.field_counter == 17
            assert len(batch.edit_info) == 1
            assert batch.edit_info[0].insert == 1
            assert batch.edit_info[0].text_field_status.value == "Severance"
            assert batch.edit_info[0].text_field_status.start == len("Severance")
            assert batch.edit_info[0].text_field_status.end == len("Severance")

            remote.disconnect()

        asyncio.run(_exercise())


def test_mock_tv_fixture_reconnect_cert_rotation_and_ime_fallback(tmp_path: Path) -> None:
    """Independently verify MockAndroidTV reconnect, cert rotation, coalesced frames, and IME fallback."""
    cert_pem, key_pem = generate_selfsigned_cert("ReconnectRefClient")
    cert_file = tmp_path / "client.crt"
    key_file = tmp_path / "client.key"
    cert_file.write_bytes(cert_pem)
    key_file.write_bytes(key_pem)

    # Also exercise split-varint + coalesced-frame decoding in pop_varint_frames
    msg_a = RemoteMessage()
    msg_a.remote_ping_request.val1 = 1
    msg_b = RemoteMessage()
    msg_b.remote_app_link_launch_request.app_link = "https://example.tv/" + ("x" * 180)
    combined = encode_varint_frame(msg_a) + encode_varint_frame(msg_b)
    buf = bytearray()
    decoded_raws: list[bytes] = []
    for byte in combined:
        buf.append(byte)
        decoded_raws.extend(pop_varint_frames(buf))
    assert not buf and len(decoded_raws) == 2
    assert RemoteMessage.FromString(decoded_raws[0]) == msg_a
    assert RemoteMessage.FromString(decoded_raws[1]) == msg_b

    # Verify reference protobuf builder matches androidtvremote2 0.3.3 feature intersection
    restricted = int(Feature.PING | Feature.KEY | Feature.IME | Feature.POWER | Feature.APP_LINK)
    ref = build_reference_remote_messages(
        server_features=restricted,
        ping_val=99,
        ime_counter=5,
        ime_field_counter=6,
        launch_package="com.example.app",
        launch_url="https://example.tv/a",
        keys=["BACK"],
        text="hi",
    )
    assert ref["configure"].remote_configure.code1 == restricted
    assert ref["set_active"].remote_set_active.active == restricted
    assert ref["ping_response"].remote_ping_response.val1 == 99

    with MockAndroidTV(
        server_features=int(FULL_SERVER_FEATURES),
        initial_power=True,
        initial_app="com.example.first",
        initial_volume=6,
        coalesce_initial_state=True,
    ) as tv:
        tv.add_paired_client_cert_pem(cert_pem)
        original_sha256 = tv.server_cert_sha256

        async def _exercise() -> None:
            loop = asyncio.get_running_loop()
            remote = AndroidTVRemote(
                "ReconnectRefClient",
                str(cert_file),
                str(key_file),
                LOOPBACK,
                api_port=tv.api_port,
                pair_port=tv.pair_port,
                loop=loop,
            )
            await asyncio.wait_for(remote.async_connect(), timeout=4.0)
            s1 = await asyncio.to_thread(tv.wait_for_api_ready, min_session_index=1, timeout=4.0)

            # IME batch_edit fallback after 0-counter key_inject
            tv.send_ime_key_inject(s1, app_package="com.example.fb", counter=0, field_counter=0)
            tv.send_ime_batch_edit(s1, ime_counter=31, field_counter=42)
            tv.send_ping(s1, val1=77)
            await asyncio.to_thread(
                s1.wait_for_messages,
                lambda ms: any(m.HasField("remote_ping_response") and m.remote_ping_response.val1 == 77 for m in ms),
                3.0,
            )
            remote.send_text("fallback")
            msgs = await asyncio.to_thread(
                s1.wait_for_messages,
                lambda ms: any(m.HasField("remote_ime_batch_edit") for m in ms),
                3.0,
            )
            batch = next(m.remote_ime_batch_edit for m in msgs if m.HasField("remote_ime_batch_edit"))
            assert (batch.ime_counter, batch.field_counter) == (31, 42)

            # Rotate server certificate and drop s1; verify new server cert DER differs
            new_der = tv.rotate_server_cert(drop_active=True)
            assert hashlib.sha256(new_der).digest() != original_sha256
            assert await asyncio.to_thread(s1.closed.wait, 3.0)
            remote.disconnect()

            # Reconnect sees rotated server cert on session #2
            await asyncio.wait_for(remote.async_connect(), timeout=4.0)
            s2 = await asyncio.to_thread(tv.wait_for_api_ready, min_session_index=2, timeout=4.0)
            assert s2.server_cert_der == new_der
            remote.disconnect()

        asyncio.run(_exercise())


# ---------------------------------------------------------------------------
# Part 2: Cathode single-binary Remote v2 integration tests
# ---------------------------------------------------------------------------


def test_pair_success_creates_private_certs_and_raw_peer_pin(tmp_path: Path) -> None:
    """`build/cathode pair` completes Polo v2, writes 0700 dir, 0600 client.crt/key & 32-byte peer.sha256."""
    cert_dir = tmp_path / "certs"
    with MockAndroidTV() as tv:
        result, pair_sess = _run_cathode_pair(
            cert_dir=cert_dir,
            mock_tv=tv,
            tmp_home=tmp_path,
            pin_provider=lambda s: s.pin,
        )
        assert result.returncode == 0, f"pair failed: stdout={result.stdout!r} stderr={result.stderr!r}"
        assert pair_sess.paired_ok, f"mock TV did not mark pairing ok: error={pair_sess.error!r}"
        _assert_pairing_messages_match_reference(pair_sess, expect_secret=True)

        # Verify directory and files exist with private permissions
        assert cert_dir.is_dir()
        _assert_private_mode(cert_dir, 0o700)

        client_crt = cert_dir / "client.crt"
        client_key = cert_dir / "client.key"
        peer_pin = cert_dir / "peer.sha256"
        assert client_crt.is_file()
        assert client_key.is_file()
        assert peer_pin.is_file()

        _assert_private_mode(client_crt, 0o600)
        _assert_private_mode(client_key, 0o600)
        assert (stat.S_IMODE(peer_pin.stat().st_mode) & 0o077) == 0

        # Verify client.crt and client.key are a matching RSA PEM pair matching the wire TLS cert
        cert = x509.load_pem_x509_certificate(client_crt.read_bytes())
        key = serialization.load_pem_private_key(client_key.read_bytes(), password=None)
        assert isinstance(key, rsa.RSAPrivateKey)
        assert cert.public_key().public_numbers() == key.public_key().public_numbers()
        assert cert.public_bytes(serialization.Encoding.DER) == pair_sess.client_cert_der

        # Verify peer.sha256 contains the exact 32-byte raw SHA-256 of the TV cert's DER
        raw_pin = peer_pin.read_bytes()
        assert len(raw_pin) == 32
        assert raw_pin == tv.server_cert_sha256


def test_pair_wrong_pin_rejected_and_no_pin_installed(tmp_path: Path) -> None:
    """Wrong PIN (both bad check byte and wrong nonce/STATUS_BAD_SECRET) fails and never installs peer.sha256."""
    with MockAndroidTV() as tv:
        # Case 1: Wrong check byte (client-side check-byte rejection)
        cert_dir_a = tmp_path / "certs_bad_check"
        res_a, sess_a = _run_cathode_pair(
            cert_dir=cert_dir_a,
            mock_tv=tv,
            tmp_home=tmp_path,
            pin_provider=lambda s: f"{(int(s.pin[:2], 16) ^ 0xFF):02X}{s.pin[2:]}",
            session_index=1,
        )
        assert res_a.returncode != 0, "wrong check-byte PIN must fail"
        assert not sess_a.paired_ok
        assert not (cert_dir_a / "peer.sha256").exists(), "peer.sha256 must not be installed on failed pair"
        assert len(tv.paired_client_ders) == 0

        # Case 2: Wrong nonce whose check byte matches THAT nonce -> server rejects with STATUS_BAD_SECRET
        cert_dir_b = tmp_path / "certs_bad_secret"

        def _wrong_nonce_pin(sess: PairSessionRecord) -> str:
            alt_nonce = bytes([(sess.nonce[0] ^ 0x01), sess.nonce[1]])
            pin, _, _ = compute_polo_pin_and_secret(
                sess.client_cert_der, sess.server_cert_der, nonce=alt_nonce
            )
            return pin

        res_b, sess_b = _run_cathode_pair(
            cert_dir=cert_dir_b,
            mock_tv=tv,
            tmp_home=tmp_path,
            pin_provider=_wrong_nonce_pin,
            session_index=2,
        )
        assert res_b.returncode != 0, "server-rejected STATUS_BAD_SECRET PIN must fail"
        assert not sess_b.paired_ok
        assert sess_b.error == "bad secret"
        assert not (cert_dir_b / "peer.sha256").exists(), "peer.sha256 must not be installed on STATUS_BAD_SECRET"
        assert len(tv.paired_client_ders) == 0


def test_native_handshake_feature_negotiation_and_ping(tmp_path: Path) -> None:
    """Verify native Remote v2 handshake, feature intersection, and ping/pong against androidtvremote2 0.3.3."""
    cert_dir = tmp_path / "certs"
    # Advertise a subset of features (omit VOLUME and VOICE) to test real bitmask intersection
    restricted_features = int(
        Feature.PING | Feature.KEY | Feature.IME | Feature.POWER | Feature.APP_LINK
    )
    ref = build_reference_remote_messages(
        server_features=restricted_features,
        ping_val=778899,
        ime_counter=7,
        ime_field_counter=3,
        launch_package="com.example.player",
        launch_url="https://example.tv/open",
        keys=["DPAD_RIGHT"],
        text="abc",
    )

    with MockAndroidTV(server_features=restricted_features) as tv:
        pair_res, _ = _run_cathode_pair(
            cert_dir=cert_dir,
            mock_tv=tv,
            tmp_home=tmp_path,
            pin_provider=lambda s: s.pin,
        )
        assert pair_res.returncode == 0, pair_res.stderr

        with _CathodeGateway(cert_dir=cert_dir, mock_tv=tv, tmp_home=tmp_path) as gw:
            sess = tv.wait_for_api_ready(min_session_index=1, timeout=5.0)
            assert sess.client_configure is not None
            assert sess.client_set_active is not None

            # Compare negotiated feature bitmasks directly against androidtvremote2 0.3.3
            ref_code1 = ref["configure"].remote_configure.code1
            got_code1 = sess.client_configure.remote_configure.code1
            assert (got_code1 & ~restricted_features) == 0, (
                f"client advertised unsupported features: {got_code1:#x} vs server {restricted_features:#x}"
            )
            assert got_code1 == ref_code1, (
                f"negotiated code1 {got_code1:#x} != androidtvremote2 reference {ref_code1:#x}"
            )
            assert sess.client_configure.remote_configure.HasField("device_info")
            assert sess.client_configure.remote_configure.device_info.unknown1 == (
                ref["configure"].remote_configure.device_info.unknown1
            )
            assert sess.client_configure.remote_configure.device_info.unknown2 == (
                ref["configure"].remote_configure.device_info.unknown2
            )
            assert sess.client_configure.remote_configure.device_info.package_name != ""
            assert sess.client_configure.remote_configure.device_info.app_version != ""

            got_active = sess.client_set_active.remote_set_active.active
            assert got_active == ref["set_active"].remote_set_active.active

            # Ping / pong round-trip for multiple distinct values
            for ping_val in (778899, 13579):
                tv.send_ping(sess, val1=ping_val)
                msgs = sess.wait_for_messages(
                    lambda ms, expected=ping_val: any(
                        m.HasField("remote_ping_response")
                        and m.remote_ping_response.val1 == expected
                        for m in ms
                    ),
                    timeout=3.0,
                )
                pong = next(
                    m
                    for m in msgs
                    if m.HasField("remote_ping_response")
                    and m.remote_ping_response.val1 == ping_val
                )
                if ping_val == 778899:
                    assert pong.remote_ping_response == ref["ping_response"].remote_ping_response

            # Gateway MCP endpoint still healthy
            state = gw.wait_state(lambda s: s.get("connected") is True, timeout=4.0)
            assert state["connected"] is True


def test_native_state_ime_counters_app_volume_power(tmp_path: Path) -> None:
    """Verify tv_state tracks power/app/volume/muted and IME counters update from key_inject, show_request & batch_edit."""
    cert_dir = tmp_path / "certs"
    with MockAndroidTV(
        server_features=int(FULL_SERVER_FEATURES),
        initial_power=True,
        initial_app="com.google.android.tvlauncher",
        initial_volume=12,
        initial_volume_max=25,
        initial_muted=False,
        initial_ime_counter=7,
        initial_ime_field_counter=3,
        coalesce_initial_state=True,
    ) as tv:
        pair_res, _ = _run_cathode_pair(
            cert_dir=cert_dir,
            mock_tv=tv,
            tmp_home=tmp_path,
            pin_provider=lambda s: s.pin,
        )
        assert pair_res.returncode == 0, pair_res.stderr

        with _CathodeGateway(cert_dir=cert_dir, mock_tv=tv, tmp_home=tmp_path) as gw:
            # Verify MCP auth & discovery
            with pytest.raises(HTTPError) as exc_info:
                gw.rpc("tools/list", headers={"Authorization": "Bearer wrong-token"})
            assert exc_info.value.code == 401

            init = gw.initialize()
            assert init["protocolVersion"] == "2025-11-25"
            tool_names = {t["name"] for t in gw.rpc("tools/list")["tools"]}
            assert tool_names == {"tv_state", "tv_eval", "tv_screenshot", "tv_upcoming", "tv_watchlist"}

            sess = tv.wait_for_api_ready(min_session_index=1, timeout=5.0)
            state = gw.wait_state(
                lambda s: (
                    s.get("connected") is True
                    and s.get("power") is True
                    and s.get("active_app") == "com.google.android.tvlauncher"
                    and s.get("volume") == 12
                    and s.get("muted") is False
                ),
                timeout=4.0,
            )
            assert state == {
                "connected": True,
                "power": True,
                "active_app": "com.google.android.tvlauncher",
                "volume": 12,
                "muted": False,
            }

            # Power off & volume muted updates
            tv.send_power(sess, False)
            tv.send_volume(sess, level=19, volume_max=25, muted=True)
            state = gw.wait_state(
                lambda s: s.get("power") is False and s.get("volume") == 19 and s.get("muted") is True,
                timeout=4.0,
            )
            assert state["active_app"] == "com.google.android.tvlauncher"

            # Power back on, unmute, change app + IME counters via remote_ime_key_inject
            tv.send_power(sess, True)
            tv.send_volume(sess, level=5, volume_max=25, muted=False)
            tv.send_ime_key_inject(
                sess,
                app_package="com.netflix.ninja",
                counter=11,
                field_counter=4,
            )
            gw.wait_state(
                lambda s: (
                    s.get("power") is True
                    and s.get("volume") == 5
                    and s.get("muted") is False
                    and s.get("active_app") == "com.netflix.ninja"
                ),
                timeout=4.0,
            )

            # Text send uses counters (11, 4) from remote_ime_key_inject
            gw.tv_eval('tv.text("alpha", false); return true')
            msgs = sess.wait_for_messages(
                lambda ms: any(
                    m.HasField("remote_ime_batch_edit")
                    and len(m.remote_ime_batch_edit.edit_info) == 1
                    and m.remote_ime_batch_edit.edit_info[0].text_field_status.value == "alpha"
                    for m in ms
                ),
                timeout=3.0,
            )
            alpha_batch = next(
                m.remote_ime_batch_edit
                for m in msgs
                if m.HasField("remote_ime_batch_edit")
                and m.remote_ime_batch_edit.edit_info[0].text_field_status.value == "alpha"
            )
            assert (alpha_batch.ime_counter, alpha_batch.field_counter) == (11, 4)

            # remote_ime_show_request updates field_counter to 9 while preserving ime_counter=11
            tv.send_ime_show_request(sess, field_counter=9)
            # Ping round-trip acts as an ordering barrier so show_request is processed first
            tv.send_ping(sess, val1=101)
            sess.wait_for_messages(
                lambda ms: any(
                    m.HasField("remote_ping_response") and m.remote_ping_response.val1 == 101
                    for m in ms
                ),
                timeout=3.0,
            )
            gw.tv_eval('tv.text("beta", false); return true')
            msgs = sess.wait_for_messages(
                lambda ms: any(
                    m.HasField("remote_ime_batch_edit")
                    and len(m.remote_ime_batch_edit.edit_info) == 1
                    and m.remote_ime_batch_edit.edit_info[0].text_field_status.value == "beta"
                    for m in ms
                ),
                timeout=3.0,
            )
            beta_batch = next(
                m.remote_ime_batch_edit
                for m in msgs
                if m.HasField("remote_ime_batch_edit")
                and m.remote_ime_batch_edit.edit_info[0].text_field_status.value == "beta"
            )
            assert (beta_batch.ime_counter, beta_batch.field_counter) == (11, 9)

            # Fallback counters from remote_ime_batch_edit when key_inject carried 0 counters
            tv.send_ime_key_inject(
                sess,
                app_package="com.example.search",
                counter=0,
                field_counter=0,
            )
            tv.send_ime_batch_edit(sess, ime_counter=33, field_counter=44)
            tv.send_ping(sess, val1=102)
            sess.wait_for_messages(
                lambda ms: any(
                    m.HasField("remote_ping_response") and m.remote_ping_response.val1 == 102
                    for m in ms
                ),
                timeout=3.0,
            )
            gw.wait_state(lambda s: s.get("active_app") == "com.example.search", timeout=3.0)
            gw.tv_eval('tv.text("gamma", false); return true')
            msgs = sess.wait_for_messages(
                lambda ms: any(
                    m.HasField("remote_ime_batch_edit")
                    and len(m.remote_ime_batch_edit.edit_info) == 1
                    and m.remote_ime_batch_edit.edit_info[0].text_field_status.value == "gamma"
                    for m in ms
                ),
                timeout=3.0,
            )
            gamma_batch = next(
                m.remote_ime_batch_edit
                for m in msgs
                if m.HasField("remote_ime_batch_edit")
                and m.remote_ime_batch_edit.edit_info[0].text_field_status.value == "gamma"
            )
            assert (gamma_batch.ime_counter, gamma_batch.field_counter) == (33, 44)


def test_native_tv_eval_launch_keys_and_submit_text(tmp_path: Path) -> None:
    """Exercise tv_eval launch, keys, submit text, and wait_for_app via MCP; compare wire protobufs to androidtvremote2 0.3.3."""
    cert_dir = tmp_path / "certs"
    ref = build_reference_remote_messages(
        server_features=int(FULL_SERVER_FEATURES),
        ping_val=555,
        ime_counter=7,
        ime_field_counter=3,
        launch_package="com.example.player",
        launch_url="https://example.tv/watch/42",
        keys=["DPAD_RIGHT", "DPAD_CENTER", "HOME"],
        text="Severance",
    )

    with MockAndroidTV(
        server_features=int(FULL_SERVER_FEATURES),
        initial_power=True,
        initial_app="com.google.android.tvlauncher",
        initial_volume=14,
        initial_muted=False,
        initial_ime_counter=7,
        initial_ime_field_counter=3,
    ) as tv:
        pair_res, _ = _run_cathode_pair(
            cert_dir=cert_dir,
            mock_tv=tv,
            tmp_home=tmp_path,
            pin_provider=lambda s: s.pin,
        )
        assert pair_res.returncode == 0, pair_res.stderr

        with _CathodeGateway(cert_dir=cert_dir, mock_tv=tv, tmp_home=tmp_path) as gw:
            sess = tv.wait_for_api_ready(min_session_index=1, timeout=5.0)
            gw.wait_state(lambda s: s.get("connected") is True, timeout=4.0)

            # Simulate TV switching to com.example.player once launch request arrives
            def _switch_app_on_launch() -> None:
                try:
                    sess.wait_for_messages(
                        lambda ms: any(
                            m.HasField("remote_app_link_launch_request")
                            and "com.example.player" in m.remote_app_link_launch_request.app_link
                            for m in ms
                        ),
                        timeout=4.0,
                    )
                    tv.send_ime_key_inject(
                        sess,
                        app_package="com.example.player",
                        counter=7,
                        field_counter=3,
                    )
                except Exception:
                    pass

            watcher = threading.Thread(target=_switch_app_on_launch, daemon=True)
            watcher.start()
            try:
                eval_out = gw.tv_eval(
                    """
                    tv.launch("com.example.player")
                    local st = tv.wait_for_app("com.example.player", 3000)
                    tv.launch("https://example.tv/watch/42")
                    tv.keys({"RIGHT", "CENTER", "KEYCODE_HOME"}, 10)
                    tv.text("Severance", true)
                    print("done:" .. st.active_app)
                    return {app=st.active_app, volume=tv.state().volume}
                    """,
                    timeout_ms=6000,
                )
            finally:
                watcher.join(timeout=2.0)

            assert eval_out["result"] == {"app": "com.example.player", "volume": 14}
            assert eval_out["logs"] == ["done:com.example.player"]
            assert eval_out["elapsed_ms"] >= 0

            # Wait for trailing submit KEYCODE_ENTER and compare every protobuf message to androidtvremote2 0.3.3
            msgs = sess.wait_for_messages(
                lambda ms: sum(1 for m in ms if m.HasField("remote_key_inject")) >= 4,
                timeout=3.0,
            )

            launches = [m for m in msgs if m.HasField("remote_app_link_launch_request")]
            assert len(launches) == 2
            assert launches[0] == ref["launch_package"]
            assert launches[1] == ref["launch_url"]

            key_msgs = [m for m in msgs if m.HasField("remote_key_inject")]
            assert len(key_msgs) == 4
            assert key_msgs[:3] == ref["keys"]
            assert key_msgs[3] == ref["submit_enter"]

            text_msgs = [m for m in msgs if m.HasField("remote_ime_batch_edit")]
            assert len(text_msgs) == 1
            assert text_msgs[0] == ref["text"]

            # Verify ordering: text batch edit arrives strictly before submit KEYCODE_ENTER
            text_idx = msgs.index(text_msgs[0])
            enter_idx = msgs.index(key_msgs[3])
            assert text_idx < enter_idx, "submit KEYCODE_ENTER must follow remote_ime_batch_edit"


def test_native_reconnect_after_disconnect(tmp_path: Path) -> None:
    """Dropping the Remote v2 TLS connection causes automatic reconnect and state/control recovery."""
    cert_dir = tmp_path / "certs"
    with MockAndroidTV(
        server_features=int(FULL_SERVER_FEATURES),
        initial_power=True,
        initial_app="com.example.initial",
        initial_volume=10,
        initial_muted=False,
    ) as tv:
        pair_res, _ = _run_cathode_pair(
            cert_dir=cert_dir,
            mock_tv=tv,
            tmp_home=tmp_path,
            pin_provider=lambda s: s.pin,
        )
        assert pair_res.returncode == 0, pair_res.stderr

        with _CathodeGateway(cert_dir=cert_dir, mock_tv=tv, tmp_home=tmp_path) as gw:
            sess1 = tv.wait_for_api_ready(min_session_index=1, timeout=5.0)
            gw.wait_state(
                lambda s: s.get("connected") is True and s.get("active_app") == "com.example.initial",
                timeout=4.0,
            )

            # Invalid batches must not emit even the valid prefix.
            invalid = gw.tool("tv_eval", code='return tv.keys({"HOME", "BAD_KEY_NAME"})')
            assert invalid["isError"]
            # Drop the TV between keys. The macro must stop even if the new
            # session is already ready by the time CENTER would be sent.
            tv.initial_app = "com.example.reconnected"
            tv.initial_volume = 21
            with ThreadPoolExecutor(max_workers=1) as pool:
                macro = pool.submit(
                    gw.tool, "tv_eval", code='return tv.keys({"RIGHT", "CENTER"}, 1500)'
                )
                sent = sess1.wait_for_messages(
                    lambda ms: any(m.HasField("remote_key_inject") for m in ms)
                )
                assert [m.remote_key_inject.key_code for m in sent
                        if m.HasField("remote_key_inject")] == [RemoteKeyCode.KEYCODE_DPAD_RIGHT]
                sess1.drop()
                assert sess1.closed.wait(timeout=3.0)
                sess2 = tv.wait_for_api_ready(min_session_index=2, timeout=6.0)
                assert macro.result(timeout=5)["isError"]
            assert sess2.client_configure is not None
            assert sess2.client_set_active is not None

            state = gw.wait_state(
                lambda s: (
                    s.get("connected") is True
                    and s.get("active_app") == "com.example.reconnected"
                    and s.get("volume") == 21
                ),
                timeout=5.0,
            )
            assert state["connected"] is True

            # Verify commands flow over the new reconnected session
            gw.tv_eval('tv.keys({"BACK"}, 10); return true')
            msgs2 = sess2.wait_for_messages(
                lambda ms: any(
                    m.HasField("remote_key_inject")
                    and m.remote_key_inject.key_code == RemoteKeyCode.KEYCODE_BACK
                    for m in ms
                ),
                timeout=3.0,
            )
            back = next(m.remote_key_inject for m in msgs2 if m.HasField("remote_key_inject"))
            assert back.key_code == RemoteKeyCode.KEYCODE_BACK
            assert back.direction == RemoteDirection.SHORT


def test_native_changed_server_cert_rejected(tmp_path: Path) -> None:
    """Rotating the mock TV certificate breaks peer.sha256 pin; Cathode rejects reconnect and cold start."""
    cert_dir = tmp_path / "certs"
    with MockAndroidTV(server_features=int(FULL_SERVER_FEATURES)) as tv:
        pair_res, _ = _run_cathode_pair(
            cert_dir=cert_dir,
            mock_tv=tv,
            tmp_home=tmp_path,
            pin_provider=lambda s: s.pin,
        )
        assert pair_res.returncode == 0, pair_res.stderr
        pinned_sha256 = (cert_dir / "peer.sha256").read_bytes()
        assert pinned_sha256 == tv.server_cert_sha256

        # Part A: Mid-session cert rotation + drop
        with _CathodeGateway(cert_dir=cert_dir, mock_tv=tv, tmp_home=tmp_path) as gw:
            sess1 = tv.wait_for_api_ready(min_session_index=1, timeout=5.0)
            gw.wait_state(lambda s: s.get("connected") is True, timeout=4.0)

            accepts_before = tv.api_accept_count
            new_der = tv.rotate_server_cert(drop_active=True)
            assert hashlib.sha256(new_der).digest() != pinned_sha256
            assert sess1.closed.wait(timeout=3.0)

            # Wait for at least one reconnect attempt to the rotated-cert server
            tv.wait_for_api_accept(min_count=accepts_before + 1, timeout=5.0)
            # Give any rejected post-handshake close a brief moment to settle
            gw.wait_state(lambda s: s.get("connected") is False, timeout=4.0)

            # Control attempts must fail and must never transmit protobufs to the rogue cert
            eval_err = gw.tool("tv_eval", code='return tv.keys({"HOME"})', timeout_ms=1500)
            assert eval_err.get("isError"), f"expected tv_eval error after cert change, got {eval_err}"

            # No session using the rotated cert may ever complete handshake or receive client protobufs
            rotated_sessions = [s for s in tv.api_sessions if s.server_cert_der == new_der]
            for rs in rotated_sessions:
                assert not rs.ready.is_set(), "client must not complete handshake with rotated server cert"
                assert rs.received_messages == [], (
                    f"client sent protobuf messages to unpinned server cert: {rs.received_messages}"
                )

        # Part B: Cold start with existing peer.sha256 against the rotated server cert
        accepts_before_cold = tv.api_accept_count
        with _CathodeGateway(cert_dir=cert_dir, mock_tv=tv, tmp_home=tmp_path) as gw_cold:
            tv.wait_for_api_accept(min_count=accepts_before_cold + 1, timeout=5.0)
            time.sleep(0.15)
            state_cold = gw_cold.tv_state()
            assert state_cold["connected"] is False

            cold_err = gw_cold.tool("tv_eval", code='return tv.launch("com.example.x")', timeout_ms=1500)
            assert cold_err.get("isError"), f"expected cold-start tv_eval error on wrong cert, got {cold_err}"

            rotated_sessions = [s for s in tv.api_sessions if s.server_cert_der == new_der]
            for rs in rotated_sessions:
                assert not rs.ready.is_set()
                assert rs.received_messages == []


@pytest.mark.parametrize("push", [True, False])
@pytest.mark.parametrize("confirmed", [True, False])
async def test_native_bridge_and_control_in_one_eval(tmp_path: Path, push: bool, confirmed: bool) -> None:
    """Exercise both TV protocols in one gateway without a sidecar."""
    from aiohttp import web
    from aiohttp.test_utils import TestServer

    token = secrets.token_hex(32)
    opened = asyncio.Event()
    calls = []
    stream = web.WebSocketResponse()

    async def bridge(request):
        if request.headers.get("Authorization") != f"Bearer {token}":
            raise web.HTTPUnauthorized()
        if request.path == "/events":
            if not push:
                opened.set()
                raise web.HTTPNotFound()
            await stream.prepare(request)
            opened.set()
            await stream.receive()
            return stream
        calls.append(request.path)
        if request.path == "/tree":
            if calls.count("/tree") == 1:
                if push:
                    await stream.send_json({"type": "TYPE_VIEW_FOCUSED"})
                return web.json_response([])
            return web.json_response([dict(
                id="g1-n0", label="Severance", role="Button", bounds=[1, 2, 10, 30],
                visible=True, focused=confirmed and ("focus" in calls or "focus_and_click" in calls), focusable=True, clickable=True,
            )])
        if request.path == "/action":
            body = await request.json()
            assert body["id"] == "g1-n0"
            calls[-1] = body["action"]
            if body["action"] == "focus_and_click":
                return web.json_response({"ok": False, "focused": True})
            return web.json_response({"ok": body["action"] == "focus"})
        if request.path == "/screenshot":
            assert request.query["max_width"] == "720"
            return web.json_response({"data": "/9j/2Q==", "mimeType": "image/jpeg"})
        raise web.HTTPNotFound()

    app = web.Application()
    app.router.add_route("*", "/{route}", bridge)
    directory = tmp_path / "certs"
    async with TestServer(app) as server:
        with MockAndroidTV() as tv:
            result, _ = _run_cathode_pair(
                cert_dir=directory, mock_tv=tv, tmp_home=tmp_path, pin_provider=lambda s: s.pin
            )
            assert result.returncode == 0, result.stderr
            with _CathodeGateway(
                cert_dir=directory, mock_tv=tv, tmp_home=tmp_path,
                CATHODE_INSPECTION_TOKEN=token,
                CATHODE_INSPECTION_URL=str(server.make_url("/")),
                CATHODE_HISTORY="off",
            ) as gw:
                session = tv.wait_for_api_ready(min_session_index=1)
                await asyncio.wait_for(opened.wait(), 3)
                gw.wait_state(lambda s: s["connected"])
                out = await asyncio.to_thread(
                    gw.tool, "tv_eval", code='return tv.click(tv.wait_for_text("Severance", 850)[1].ref)'
                )
                if confirmed:
                    assert out["structuredContent"]["result"] == {"ok": True}
                    session.wait_for_messages(
                        lambda ms: any(m.remote_key_inject.key_code == RemoteKeyCode.KEYCODE_DPAD_CENTER
                                       for m in ms), timeout=2
                    )
                else:
                    err_text = out["content"][0]["text"]
                    assert out["isError"] and err_text.startswith("focus_unconfirmed\n")
                    assert "\ntrace: " in err_text and "\nscreen:\n" in err_text
                    assert "Severance" in err_text
                    assert not _pressed(session, RemoteKeyCode.KEYCODE_DPAD_CENTER)
                shot = await asyncio.to_thread(gw.tool, "tv_screenshot", max_width=720)
                assert shot["content"][0]["data"] == "/9j/2Q=="
                assert calls == ["/tree", "/tree", "focus_and_click", "/tree", "/screenshot"]
            assert gw.proc.returncode == 0


def test_native_startup_fails_closed_and_preserves_client_identity(tmp_path: Path) -> None:
    directory = tmp_path / "certs"
    env = _clean_env(
        tmp_path, CATHODE_REMOTE_MODE="native", CATHODE_CERT_DIR=str(directory),
        CATHODE_TV_HOST=LOOPBACK, CATHODE_TOKEN=secrets.token_hex(32),
        CATHODE_PORT=str(_free_loopback_port()),
    )

    def rejected(*args, **overrides):
        p = subprocess.run([CATHODE_BIN, *args], capture_output=True, timeout=3,
                           stdin=subprocess.DEVNULL, env={**env, **overrides})
        assert p.returncode == 1
        return p.stderr

    assert b"CATHODE_TV_HOST" in rejected("pair", CATHODE_TV_HOST="0.0.0.0")
    assert b"CATHODE_TV_HOST" in rejected(CATHODE_TV_HOST="192.0.2.55")
    assert b"cathode pair" in rejected()
    assert not directory.exists()
    directory.mkdir(mode=0o700)
    peer = directory / "peer.sha256"
    peer.write_bytes(secrets.token_bytes(32))
    peer.chmod(0o600)
    assert b"cathode pair" in rejected()
    assert list(directory.iterdir()) == [peer]
    with MockAndroidTV() as tv:
        result, _ = _run_cathode_pair(
            cert_dir=directory, mock_tv=tv, tmp_home=tmp_path, pin_provider=lambda s: s.pin
        )
        assert result.returncode == 0
    key = directory / "client.key"
    original = key.read_bytes()
    key.chmod(0o644)
    assert b"cathode pair" in rejected()
    assert original == key.read_bytes()
    key.chmod(0o600)
    peer.rename(directory / "original")
    peer.symlink_to("original")
    assert b"cathode pair" in rejected()
    peer.unlink()
    peer.write_bytes(b"short")
    peer.chmod(0o600)
    assert b"cathode pair" in rejected()


def _pair_and_start(tmp_path: Path, tv: MockAndroidTV, **env: str) -> _CathodeGateway:
    directory = tmp_path / "certs"
    result, _ = _run_cathode_pair(
        cert_dir=directory, mock_tv=tv, tmp_home=tmp_path, pin_provider=lambda s: s.pin
    )
    assert result.returncode == 0, result.stderr
    return _CathodeGateway(cert_dir=directory, mock_tv=tv, tmp_home=tmp_path, **env)


def _start_task(gw: _CathodeGateway, code: str) -> str:
    started = time.monotonic()
    reply = gw.rpc("tools/call", {"name": "tv_eval", "arguments": {"code": code}, "task": {}})
    assert time.monotonic() - started < 1.0, "a task must be answered before its script ends"
    assert reply["status"] == "working"
    return reply["taskId"]


def _wait_task(gw: _CathodeGateway, task_id: str, timeout: float = 5.0) -> dict[str, Any]:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        entry = gw.rpc("tasks/get", {"taskId": task_id})
        if entry["status"] != "working":
            return entry
        time.sleep(0.02)
    raise TimeoutError(f"{task_id} is still working")


def test_background_task_replies_first_and_returns_its_result(tmp_path: Path) -> None:
    with MockAndroidTV() as tv, _pair_and_start(tmp_path, tv) as gw:
        first = _start_task(gw, "tv.sleep(1500) return 1")
        second = _start_task(gw, "return 2")
        assert gw.rpc("tasks/get", {"taskId": first})["status"] == "working"
        for task_id, value in ((first, 1), (second, 2)):
            entry = _wait_task(gw, task_id)
            assert entry["status"] == "completed"
            assert entry["result"]["structuredContent"]["result"] == value


@pytest.mark.parametrize(
    "code",
    [
        'tv.sleep(5000) tv.keys({"HOME"})',
        'tv.keys({"UP", "HOME"}, 5000)',
        "while true do tv.sleep(10) end",
        'tv.wait_for_app("never.opens", 9000) tv.keys({"HOME"})',
    ],
)
def test_cancelling_a_task_stops_its_script(tmp_path: Path, code: str) -> None:
    with MockAndroidTV() as tv, _pair_and_start(tmp_path, tv) as gw:
        session = tv.wait_for_api_ready()
        gw.wait_state(lambda s: s["connected"])
        running = _start_task(gw, code)
        queued = _start_task(gw, 'tv.keys({"HOME"})')
        time.sleep(0.3)
        for task_id in (queued, running):
            gw.rpc("tasks/cancel", {"taskId": task_id})
            assert gw.rpc("tasks/get", {"taskId": task_id})["status"] == "cancelled"

        # The evaluation slot is free again long before the script would have ended.
        assert _wait_task(gw, _start_task(gw, "return 7"), timeout=1.0)["status"] == "completed"
        assert not _pressed(session, RemoteKeyCode.KEYCODE_HOME)


def test_shutdown_stops_a_running_task(tmp_path: Path) -> None:
    with MockAndroidTV() as tv, _pair_and_start(tmp_path, tv) as gw:
        _start_task(gw, "tv.sleep(9000)")
        time.sleep(0.2)
        started = time.monotonic()
        gw.proc.terminate()
        assert gw.proc.wait(timeout=5) == 0
        assert time.monotonic() - started < 3


def _pressed(session: Any, code: int) -> bool:
    return any(
        m.HasField("remote_key_inject") and m.remote_key_inject.key_code == code
        for m in session.received_messages
    )


def test_device_argument_controls_the_named_tv(tmp_path: Path) -> None:
    certs = tmp_path / ".config" / "cathode" / "certs"
    with MockAndroidTV(initial_app="living.app") as living, MockAndroidTV(initial_app="bedroom.app") as bedroom:
        devices = {"kitchen": {"host": LOOPBACK, "api_port": _free_loopback_port()}}
        for name, tv in (("living", living), ("bedroom", bedroom)):
            result, _ = _run_cathode_pair(
                cert_dir=certs / name, mock_tv=tv, tmp_home=tmp_path, pin_provider=lambda s: s.pin
            )
            assert result.returncode == 0, result.stderr
            devices[name] = {"host": LOOPBACK, "api_port": tv.api_port}
        fleet = tmp_path / "devices.json"
        fleet.write_text(json.dumps({"default": "living", "devices": devices}))

        with _CathodeGateway(
            cert_dir=certs, mock_tv=living, tmp_home=tmp_path, CATHODE_DEVICES_FILE=str(fleet)
        ) as gw:
            sessions = {
                "living": living.wait_for_api_ready(),
                "bedroom": bedroom.wait_for_api_ready(),
            }
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                states = {n: gw.tool("tv_state", device=n)["structuredContent"] for n in sessions}
                if all(s["connected"] and s["active_app"] for s in states.values()):
                    break
                time.sleep(0.05)
            assert states["living"]["active_app"] == "living.app"
            assert states["bedroom"]["active_app"] == "bedroom.app"
            assert states["bedroom"]["devices"] == ["bedroom", "kitchen", "living"]

            gw.tool("tv_eval", device="bedroom", code='return tv.keys({"HOME"})')
            sessions["bedroom"].wait_for_messages(
                lambda ms: any(m.remote_key_inject.key_code == RemoteKeyCode.KEYCODE_HOME for m in ms), timeout=2
            )
            gw.tool("tv_eval", code='return tv.keys({"DPAD_UP"})')
            sessions["living"].wait_for_messages(
                lambda ms: any(m.remote_key_inject.key_code == RemoteKeyCode.KEYCODE_DPAD_UP for m in ms), timeout=2
            )
            assert not _pressed(sessions["living"], RemoteKeyCode.KEYCODE_HOME)
            assert not _pressed(sessions["bedroom"], RemoteKeyCode.KEYCODE_DPAD_UP)

            unpaired = gw.rpc("tools/call", {"name": "tv_state", "arguments": {"device": "kitchen"}})
            assert unpaired["isError"] and unpaired["content"][0]["text"] == "device_not_paired"


async def test_bridge_requests_reuse_one_connection(tmp_path: Path) -> None:
    from aiohttp import web
    from aiohttp.test_utils import TestServer

    transports = []

    async def bridge(request):
        if request.path == "/events":
            raise web.HTTPNotFound()
        transports.append(request.transport)
        if request.path == "/tree":
            return web.json_response([])
        return web.json_response({"ok": True})

    app = web.Application()
    app.router.add_route("*", "/{route}", bridge)
    directory = tmp_path / "certs"
    async with TestServer(app) as server:
        with MockAndroidTV() as tv:
            result, _ = await asyncio.to_thread(
                _run_cathode_pair,
                cert_dir=directory, mock_tv=tv, tmp_home=tmp_path, pin_provider=lambda s: s.pin,
            )
            assert result.returncode == 0, result.stderr
            with _CathodeGateway(
                cert_dir=directory, mock_tv=tv, tmp_home=tmp_path,
                CATHODE_INSPECTION_TOKEN=secrets.token_hex(32),
                CATHODE_INSPECTION_URL=str(server.make_url("/")),
                CATHODE_HISTORY="off",
            ) as gw:
                for _ in range(2):
                    await asyncio.to_thread(gw.tv_eval, "for i = 1, 5 do tv.snapshot() end return true")
                assert len(transports) == 10
                assert len(set(map(id, transports))) == 1

                # The Bridge restarts or drops the idle connection. The next command must not
                # fail, and must reach the TV exactly once.
                transports[-1].close()
                await asyncio.sleep(0.2)
                out = await asyncio.to_thread(gw.tv_eval, "return tv.seek(1000)")
                assert out["result"] == {"ok": True}
                assert len(transports) == 11
                assert transports[-1] is not transports[-2]


MACROS_URI = "skill://cathode/references/macros.md"


class _Listener:
    """One open `subscriptions/listen` stream."""

    def __init__(self, gw: _CathodeGateway, request_id: Any, uris: list[str]) -> None:
        self.messages: queue.Queue[dict[str, Any]] = queue.Queue()
        self.ended = threading.Event()
        body = {
            "jsonrpc": "2.0", "id": request_id, "method": "subscriptions/listen",
            "params": {"notifications": {"resourceSubscriptions": uris}},
        }
        self._resp = urlopen(Request(gw.url, json.dumps(body).encode(), {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "Authorization": f"Bearer {gw.token}",
        }), timeout=30)
        assert self._resp.headers.get_content_type() == "text/event-stream"
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self) -> None:
        try:
            for line in self._resp:
                if line.startswith(b"data:"):
                    self.messages.put(json.loads(line[5:]))
        except (OSError, ValueError, AttributeError):
            pass
        self.ended.set()

    def next(self, timeout: float = 2.0) -> dict[str, Any]:
        return self.messages.get(timeout=timeout)

    def close(self) -> None:
        # Shut the socket down first: `close` alone waits for the reader thread.
        self._resp.fp.raw._sock.shutdown(socket.SHUT_RDWR)


def test_subscriptions_stay_open_and_push_updates(tmp_path: Path) -> None:
    with MockAndroidTV() as tv, _pair_and_start(tmp_path, tv) as gw:
        listeners = [_Listener(gw, i, [MACROS_URI]) for i in ("a", 7)]
        other = _Listener(gw, "other", ["skill://cathode/SKILL.md"])
        for listener in [*listeners, other]:
            assert listener.next()["method"] == "notifications/subscriptions/acknowledged"

        # More saves than the server has worker threads, so open streams must not hold one each.
        for n in range(6):
            gw.tool("tv_eval", code="return 1", save_as=f"macro_{n}")
            for listener, request_id in zip(listeners, ("a", 7)):
                note = listener.next()
                assert note["method"] == "notifications/resources/updated"
                assert note["params"]["uri"] == MACROS_URI
                assert note["params"]["_meta"]["io.modelcontextprotocol/subscriptionId"] == request_id
        assert other.messages.empty()

        # A client that leaves doesn't disturb the others.
        listeners[0].close()
        assert listeners[0].ended.wait(2)
        gw.tool("tv_eval", code="return 1", save_as="last")
        assert listeners[1].next()["method"] == "notifications/resources/updated"

        # Open streams don't delay shutdown.
        started = time.monotonic()
        gw.proc.terminate()
        assert gw.proc.wait(timeout=5) == 0
        assert time.monotonic() - started < 3
        assert listeners[1].ended.wait(2)


async def test_wait_for_visual_change_compares_screenshots(tmp_path: Path) -> None:
    import io

    from aiohttp import web
    from aiohttp.test_utils import TestServer
    from PIL import Image, ImageDraw

    def frame(box=None) -> str:
        picture = Image.new("RGB", (320, 180), (30, 30, 60))
        if box:
            ImageDraw.Draw(picture).rectangle(box, fill=(240, 200, 40))
        out = io.BytesIO()
        picture.save(out, "JPEG", quality=80)
        return base64.b64encode(out.getvalue()).decode()

    plain, moved = frame(), frame((160, 90, 239, 134))
    replies: list[str | None] = []

    async def bridge(request):
        if request.path != "/screenshot":
            raise web.HTTPNotFound()
        assert request.query["max_width"] == "320"
        await asyncio.sleep(0.3)  # About as slow as a real TV.
        reply = replies.pop(0) if len(replies) > 1 else replies[0]
        if reply is None:
            return web.json_response({"error": "rate limit exceeded"}, status=429)
        return web.json_response({"data": reply, "mimeType": "image/jpeg"})

    app = web.Application()
    app.router.add_route("*", "/{route}", bridge)
    async with TestServer(app) as server:
        with MockAndroidTV() as tv, _pair_and_start(
            tmp_path, tv,
            CATHODE_INSPECTION_TOKEN=secrets.token_hex(32),
            CATHODE_INSPECTION_URL=str(server.make_url("/")),
        ) as gw:
            async def run(code: str, *frames: str | None):
                replies[:] = frames
                return (await asyncio.to_thread(gw.tv_eval, code))["result"]

            # The change lands before the wait starts, and Android refuses one capture.
            hit = await run(
                "tv.mark_screen() return tv.wait_for_visual_change(4000)", plain, None, plain, moved
            )
            assert hit["changed"] and 5 < hit["percent"] < 9
            area = hit["area"]
            assert abs(area["x"] - 50) < 4 and abs(area["y"] - 50) < 6
            assert abs(area["w"] - 25) < 6 and abs(area["h"] - 25) < 8

            # The last capture runs out of time, which must not hide the answer.
            still = await run("return tv.wait_for_visual_change(1500)", plain)
            assert still["changed"] is False
            small = await run("return tv.wait_for_visual_change(1200, 50)", plain, moved)
            assert small["changed"] is False

            bad = await run(
                "local ok, e = pcall(tv.wait_for_visual_change, 900) return tostring(e)", "bm90IGFuIGltYWdl"
            )
            assert "invalid_screenshot" in bad


def test_history_is_private_and_answers_from_lua(tmp_path: Path) -> None:
    """History is an ordinary SQLite file that other tools can read and write."""
    code = 'return tv.history({title="severance", from="2026-12-27", to="2026-12-27"})'
    data = tmp_path / ".local/share/cathode"
    with MockAndroidTV() as tv:
        with _pair_and_start(tmp_path, tv, TZ="America/Los_Angeles") as gw:
            assert gw.tv_eval(code)["result"] in ([], {})
        assert stat.S_IMODE(data.stat().st_mode) == 0o700
        start = int(datetime(2026, 12, 28, 4, 15, tzinfo=timezone.utc).timestamp() * 1000)
        with sqlite3.connect(data / "history.db") as db:
            for day in (0, 1):
                begin = start + day * 86_400_000
                db.execute(
                    "INSERT INTO plays(device, package, title, started_ms, ended_ms, position_ms,"
                    " duration_ms, watched_ms) VALUES('default', 'com.example.tv', 'Severance', ?, ?, 90000, 3000000, 60000)",
                    (begin, begin + 60_000),
                )
        db.close()
        with _CathodeGateway(
            cert_dir=tmp_path / "certs", mock_tv=tv, tmp_home=tmp_path, TZ="America/Los_Angeles"
        ) as gw:
            assert gw.tv_eval(code)["result"] == [{
                "title": "Severance", "package": "com.example.tv",
                "started_at": "2026-12-27T20:15:00-08:00", "ended_at": "2026-12-27T20:16:00-08:00",
                "position_ms": 90000, "duration_ms": 3000000, "watched_ms": 60000,
            }]
            assert len(gw.tv_eval("return tv.history()")["result"]) == 2


def test_off_timer_survives_a_restart_and_never_toggles_power(tmp_path: Path) -> None:
    with MockAndroidTV() as tv:
        with _pair_and_start(tmp_path, tv) as gw:
            sess = tv.wait_for_api_ready()
            gw.wait_state(lambda s: s["connected"] and s["power"])
            assert "timers" not in gw.tv_state()
            gw.tv_eval('return tv.set_timer("bedtime", {cron="0 23 * * *"})')
            gw.tv_eval('return tv.set_timer("sleep", {minutes=0.08})')
            assert [t["name"] for t in gw.tv_state()["timers"]] == ["bedtime", "sleep"]
        assert not _pressed(sess, RemoteKeyCode.KEYCODE_SLEEP)

        with _CathodeGateway(cert_dir=tmp_path / "certs", mock_tv=tv, tmp_home=tmp_path) as gw:
            sess = tv.wait_for_api_ready(min_session_index=2)
            sess.wait_for_messages(
                lambda ms: any(m.remote_key_inject.key_code == RemoteKeyCode.KEYCODE_SLEEP for m in ms), timeout=12
            )
            tv.send_power(sess, False)
            deadline = time.monotonic() + 5
            while len(gw.tv_state()["timers"]) == 2 and time.monotonic() < deadline:
                time.sleep(0.05)
            assert [t["name"] for t in gw.tv_state()["timers"]] == ["bedtime"]
            assert not _pressed(sess, RemoteKeyCode.KEYCODE_POWER)
            assert gw.tv_eval('return tv.cancel_timer("bedtime")')["result"] == {"ok": True}
            assert "timers" not in gw.tv_state()


def test_demo_cli_search_and_playback(tmp_path: Path) -> None:
    import sys

    script = Path(__file__).with_name("demo.py")
    env = _clean_env(tmp_path, CATHODE_BIN=str(CATHODE_BIN), CATHODE_BIND="invalid")
    code = """
        local d = tv.doctor()
        assert(d.connected and d.power and d.accessibility and d.media_access)
        assert(d.focus.label == "YouTube")
        assert(tv.click(tv.snapshot()[1].ref).ok)
        tv.wait_for_app("com.google.android.youtube.tv", 2000)
        local field = tv.wait_for_focus("Search", "textbox")
        assert(field.focused and field.role == "textbox" and field.label == "Search")
        tv.text("coral reef", true)
        local query = tv.wait_for_text("coral reef", 1500)[1].label
        local p = tv.playback()
        assert(tv.seek(p.positionMs + 30000).ok)
        local after = tv.wait_for_playback({playing=true, positionMs=155000, title=p.title, packageName=p.packageName})
        tv.keys({"MEDIA_PAUSE"})
        assert(tv.wait_for_playback({state="paused"}).playing == false)
        return {query=query, position=after.positionMs}
    """
    result = subprocess.run(
        [sys.executable, str(script), "eval", code], env=env, capture_output=True, text=True, timeout=20
    )
    assert result.returncode == 0, result.stderr
    assert "Simulated TV" in result.stderr
    assert json.loads(result.stdout)["result"] == {"query": "coral reef", "position": 155000}


@pytest.mark.parametrize("scenario", ["--asleep", "--no-media"])
def test_demo_doctor_distinguishes_sleep_from_missing_access(tmp_path: Path, scenario: str) -> None:
    import sys

    script = Path(__file__).with_name("demo.py")
    result = subprocess.run(
        [sys.executable, str(script), scenario, "doctor"],
        env=_clean_env(tmp_path, CATHODE_BIN=str(CATHODE_BIN)),
        capture_output=True, text=True, timeout=20, check=True,
    )
    report = json.loads(result.stdout)["result"]
    assert report["connected"] and report["bridge"]
    if scenario == "--asleep":
        assert not report["power"] and report["media_access"]
        assert report["visible_nodes"] == 0 and report["playback"] == "idle"
        assert "focus" not in report
    else:
        assert report["power"] and not report["media_access"]
        assert "playback" not in report and "notification" in report["media_hint"]


@pytest.mark.parametrize("events", ["push", "missed", "offline"])
async def test_navigation_readiness(tmp_path: Path, events: str) -> None:
    """Verify authoritative reads across event delivery, event loss and polling."""
    from aiohttp import web
    from aiohttp.test_utils import TestServer

    stream = web.WebSocketResponse()
    listening = asyncio.Event()
    reads = []
    ready_at = 0.0

    async def bridge(request):
        nonlocal ready_at
        if request.path == "/events":
            if events == "offline":
                listening.set()
                raise web.HTTPNotFound()
            await stream.prepare(request)
            listening.set()
            await stream.receive()
            return stream
        if request.path != "/tree":
            raise web.HTTPNotFound()
        reads.append(request.query.get("focus"))
        # The first read misses. An event is only a hint to re-read.
        if len(reads) == 1:
            if events == "push":
                await stream.send_json({"type": "TYPE_VIEW_FOCUSED"})
            ready_at = time.monotonic()
            return web.json_response([])
        return web.json_response([dict(
            id="new", label="Search", role="textbox", visible=True,
            focused=True, focusable=True, clickable=True, bounds=[1, 2, 10, 30],
        )])

    app = web.Application()
    app.router.add_route("*", "/{route}", bridge)
    directory = tmp_path / "certs"
    async with TestServer(app) as server, asyncio.timeout(20):
        with MockAndroidTV() as tv:
            paired, _ = _run_cathode_pair(
                cert_dir=directory, mock_tv=tv, tmp_home=tmp_path, pin_provider=lambda s: s.pin,
            )
            assert paired.returncode == 0
            with _CathodeGateway(
                cert_dir=directory, mock_tv=tv, tmp_home=tmp_path,
                CATHODE_INSPECTION_TOKEN=secrets.token_hex(32),
                CATHODE_INSPECTION_URL=str(server.make_url("/")), CATHODE_HISTORY="off",
            ) as gw:
                session = tv.wait_for_api_ready()
                await asyncio.wait_for(listening.wait(), 3)
                gw.wait_state(lambda s: s.get("power") is True)
                for name, expr in [
                    ("focus", 'tv.wait_for_focus("Search").label'),
                    ("text", 'tv.wait_for_text("Search",500)[1].label'),
                    ("any", 'tv.wait_for_any_text({"Search","Other"},500).matched'),
                ]:
                    reads.clear()
                    result = await asyncio.to_thread(gw.tv_eval, "return " + expr)
                    elapsed = (time.monotonic() - ready_at) * 1000
                    assert result["result"] == "Search"
                    assert reads == (["true", None] if name == "focus" else [None, None])
                    # Allow scheduler headroom on shared runners, but catch the old
                    # one-second missed-event wait. Functional checks above verify the fallback.
                    assert elapsed < 250, (events, name, elapsed)
                    print(f"{events} {name} readiness {elapsed:.1f} ms")
                task = asyncio.create_task(asyncio.to_thread(
                    gw.tv_eval, 'return tv.wait_for_app("demo.player",500).active_app'
                ))
                await asyncio.sleep(0.030)
                start = time.monotonic()
                tv.send_ime_key_inject(session, app_package="demo.player", counter=3, field_counter=3)
                assert (await task)["result"] == "demo.player"
                elapsed = (time.monotonic() - start) * 1000
                assert elapsed < 250, (events, elapsed)
                print(f"{events} app readiness {elapsed:.1f} ms")


async def test_launcher_resume_runs_only_an_allowed_macro_on_the_sending_tv(tmp_path: Path) -> None:
    from aiohttp import web
    from aiohttp.test_utils import TestServer

    token = secrets.token_hex(32)
    stream = web.WebSocketResponse()
    listening = asyncio.Event()

    async def bridge(request):
        assert request.headers.get("Authorization") == f"Bearer {token}"
        await stream.prepare(request)
        listening.set()
        await stream.receive()
        return stream

    app = web.Application()
    app.router.add_get("/events", bridge)
    macros = tmp_path / "macros"
    macros.mkdir()
    (macros / "resume.lua").write_text('if args.episode == 7 then return tv.keys({"DPAD_UP"}) end')
    (macros / "other.lua").write_text('return tv.keys({"HOME"})')
    async with TestServer(app) as server, asyncio.timeout(15):
        with MockAndroidTV() as tv, _pair_and_start(
            tmp_path, tv, CATHODE_INSPECTION_URL=str(server.make_url("/")),
            CATHODE_INSPECTION_TOKEN=token, CATHODE_HISTORY="off",
            CATHODE_MACRO_DIR=str(macros), CATHODE_LAUNCHER_MACROS='["resume"]',
        ) as gw:
            session = tv.wait_for_api_ready()
            gw.wait_state(lambda s: s["connected"])
            await asyncio.wait_for(listening.wait(), 3)
            await stream.send_json({"type": "launcher.resume", "text": "other"})
            await stream.send_json({"type": "launcher.resume", "text": "resume", "device": "unknown", "media": {"episode": 7}})
            await asyncio.to_thread(
                session.wait_for_messages,
                lambda ms: any(m.remote_key_inject.key_code == RemoteKeyCode.KEYCODE_DPAD_UP for m in ms),
                timeout=3,
            )
            assert not _pressed(session, RemoteKeyCode.KEYCODE_HOME)
        assert gw.proc.returncode == 0


@pytest.mark.parametrize("interrupt", [False, True])
async def test_goodnight_macro_recovery_and_user_interruption(tmp_path: Path, interrupt: bool) -> None:
    from aiohttp import web
    from aiohttp.test_utils import TestServer

    stream = web.WebSocketResponse()
    listening = asyncio.Event()

    async def events(request):
        await stream.prepare(request)
        listening.set()
        await stream.receive()
        return stream

    async def playback(request):
        return web.json_response({"playing": False, "available": True})

    hooks = []
    overlays = []

    async def blank(request):
        assert "Authorization" not in request.headers
        hooks.append(await request.json())
        return web.Response(status=204)

    async def overlay(request):
        overlays.append(await request.json())
        return web.json_response({"ok": True})

    app = web.Application()
    app.router.add_get("/events", events)
    app.router.add_get("/playback", playback)
    app.router.add_post("/blank", blank)
    app.router.add_post("/overlay", overlay)
    config = tmp_path / "cartographer.json"
    macros = tmp_path / "macros"
    (macros / ".history").mkdir(parents=True)
    current = macros / "probe.lua"
    previous = macros / ".history" / "probe.prev.lua"
    broken = 'return {ok=false}'
    working = 'return tv.keys({"DPAD_UP", "DPAD_DOWN"}, 500)'
    current.write_text(broken)
    previous.write_text(working)
    async with TestServer(app) as server, asyncio.timeout(15):
        config.write_text(json.dumps({
            "enabled": True, "macros": [{"name": "probe"}],
            "blank_webhook": str(server.make_url("/blank")), "blank_settle_ms": 0,
        }))
        with MockAndroidTV() as tv, _pair_and_start(
            tmp_path, tv, CATHODE_INSPECTION_URL=str(server.make_url("/")),
            CATHODE_INSPECTION_TOKEN=secrets.token_hex(32), CATHODE_HISTORY="off",
            CATHODE_MACRO_DIR=str(macros), CATHODE_CARTOGRAPHER_CONFIG=str(config),
            CATHODE_NAVGRAPH_PATH=str(tmp_path / "navgraph.json"),
        ) as gw:
            session = tv.wait_for_api_ready()
            gw.wait_state(lambda s: s.get("power") is True)
            await asyncio.wait_for(listening.wait(), 3)
            await stream.send_json({"type": "remote.goodnight"})
            for _ in range(150):
                if _pressed(session, RemoteKeyCode.KEYCODE_DPAD_UP):
                    break
                await asyncio.sleep(0.02)
            assert _pressed(session, RemoteKeyCode.KEYCODE_DPAD_UP), gw.stderr_lines
            assert hooks == [{"device": "default"}]
            if interrupt:
                await stream.send_json({"type": "user.activity"})
            else:
                for _ in range(150):
                    if _pressed(session, RemoteKeyCode.KEYCODE_SLEEP):
                        tv.send_power(session, False)
                        break
                    await asyncio.sleep(0.02)
            for _ in range(150):
                if any("cartographer default:" in line for line in gw.stderr_lines):
                    break
                await asyncio.sleep(0.02)
            outcome = "aborted" if interrupt else "completed"
            assert any(f"cartographer default: {outcome}" in line for line in gw.stderr_lines), gw.stderr_lines
            assert _pressed(session, RemoteKeyCode.KEYCODE_SLEEP) == (not interrupt)
            assert _pressed(session, RemoteKeyCode.KEYCODE_DPAD_DOWN) == (not interrupt)
            assert not _pressed(session, RemoteKeyCode.KEYCODE_POWER)
            assert current.read_text() == (broken if interrupt else working)
            assert previous.read_text() == (working if interrupt else broken)
            assert (tmp_path / "navgraph.json.cartographer.bak").exists()
            assert any(o.get("visible") is True for o in overlays), overlays
            assert overlays[-1].get("visible") is False, overlays


def test_watchlist_mcp_controls_survive_restart_and_respect_history_off(tmp_path: Path) -> None:
    show = {"media_type": "tv", "tmdb_id": 123}
    film = {"media_type": "movie", "tmdb_id": 123}
    with MockAndroidTV() as tv:
        with _pair_and_start(tmp_path, tv) as gw:
            assert gw.tool("tv_upcoming")["structuredContent"] == {
                "items": [], "upcoming_calendar": [], "updated_ms": 0,
            }
            for bad in (
                {"action": "mark_watched", **show},
                {"action": "add", **show, "package": "file://bad"},
                {"action": "add", **show, "device": "wrong"},
                {"action": "remove", **show, "unknown": True},
                {"action": "add", "media_type": "tv", "tmdb_id": -1},
            ):
                assert gw.tool("tv_watchlist", **bad)["isError"]
            assert gw.tool("tv_upcoming", action="hide", **show)["isError"]
            assert gw.tool("tv_watchlist", action="add", **film)["structuredContent"]["ok"]
            assert gw.tool("tv_watchlist", action="add", package="com.example.tv", **show)["structuredContent"]["ok"]
            gw.tool("tv_watchlist", action="mark_watched", **show, season=2, episode=3)
            gw.tool("tv_watchlist", action="mark_watched", **show, season=1, episode=9)
            gw.tool("tv_watchlist", action="hide", **show)
            gw.tool("tv_watchlist", action="remove", **film)
        with _CathodeGateway(cert_dir=tmp_path / "certs", mock_tv=tv, tmp_home=tmp_path) as gw:
            assert gw.tool("tv_upcoming")["structuredContent"]["items"] == [{
                **show, "season": 2, "episode": 3, "watchlisted": True, "watched": True, "hidden": True,
                "package": "com.example.tv",
            }]
            saved = gw.tool("tv_watchlist", action="unhide", **show)["structuredContent"]["items"]
            assert saved[0]["hidden"] is False and saved[0]["watched"]
        with _CathodeGateway(
            cert_dir=tmp_path / "certs", mock_tv=tv, tmp_home=tmp_path, CATHODE_HISTORY="off",
        ) as gw:
            assert gw.tool("tv_watchlist", action="add", **film)["isError"]
            assert gw.tool("tv_upcoming")["isError"]


async def test_catalog_worker_publishes_to_bridge_and_caches_calendar(tmp_path: Path) -> None:
    """An empty library requires no external TMDB traffic. Only the Bridge sees its own token."""
    from aiohttp import web
    from aiohttp.test_utils import TestServer

    pushes = []
    bridge_token = secrets.token_hex(32)

    async def put_feed(request):
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        assert request.content_type == "application/json"
        pushes.append(await request.json())
        return web.json_response({"ok": True})

    async def playback(request):
        return web.json_response({"available": False})

    app = web.Application()
    app.router.add_put("/launcher/feed", put_feed)
    app.router.add_get("/playback", playback)
    async with TestServer(app) as server, asyncio.timeout(12):
        with MockAndroidTV() as tv, _pair_and_start(
            tmp_path, tv, CATHODE_INSPECTION_URL=str(server.make_url("/")),
            CATHODE_INSPECTION_TOKEN=bridge_token, CATHODE_TMDB_TOKEN="fixture-only",
        ) as gw:
            for _ in range(100):
                await asyncio.sleep(0.03)
                if pushes:
                    result = gw.tool("tv_upcoming")["structuredContent"]
                    if result["updated_ms"] > 0:
                        break
            else:
                pytest.fail(f"no publication: {gw.stderr_lines}")
            assert len(pushes) == 1
            assert pushes[0]["continue_watching"] == []
            assert pushes[0]["upcoming_calendar"] == result["upcoming_calendar"] == []
        assert gw.proc.returncode == 0


async def test_mirror_relay_end_to_end(tmp_path: Path) -> None:
    """Verifies GET /, auth rejection, CMIR forwarding, PING->PONG echo, and /mirror/stop cleanup."""
    import struct
    import aiohttp
    from aiohttp import web
    from aiohttp.test_utils import TestServer

    def cmir_pack(kind: int, payload: bytes = b"", flags: int = 0, pts_us: int = 0) -> bytes:
        return struct.pack(">4sBBHQI", b"CMIR", 1, kind, flags, pts_us, len(payload)) + payload

    async def cmir_read(reader: asyncio.StreamReader) -> tuple[int, int, int, bytes]:
        hdr = await reader.readexactly(20)
        magic, ver, kind, flags, pts_us, length = struct.unpack(">4sBBHQI", hdr)
        assert magic == b"CMIR" and ver == 1
        data = await reader.readexactly(length) if length else b""
        return kind, flags, pts_us, data

    bridge_token = secrets.token_hex(32)
    session_token = secrets.token_hex(16)  # 32 ASCII hex chars
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        mirror_port = s.getsockname()[1]
    starts: list[dict[str, Any]] = []
    stops = asyncio.Event()
    received_frames: list[tuple[int, int, bytes]] = []
    tv_done = asyncio.Event()

    async def handle_tv_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            kind, _flags, _pts, auth = await cmir_read(reader)
            assert kind == 7 and auth == session_token.encode("ascii")
            for _ in range(6):
                k, _f, pts, data = await cmir_read(reader)
                received_frames.append((k, pts, data))
                if k == 5:  # PING -> PONG
                    writer.write(cmir_pack(6, b"", 0, pts))
                    await writer.drain()
        finally:
            writer.close()
            tv_done.set()

    tv_server = await asyncio.start_server(handle_tv_client, "127.0.0.1", 0)
    tv_tcp_port = tv_server.sockets[0].getsockname()[1]

    async def mirror_start(request: web.Request) -> web.Response:
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        starts.append(await request.json())
        return web.json_response({"ok": True, "port": tv_tcp_port, "token": session_token})

    async def mirror_stop(request: web.Request) -> web.Response:
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        stops.set()
        return web.json_response({"ok": True})

    app = web.Application()
    app.router.add_post("/mirror/start", mirror_start)
    app.router.add_post("/mirror/stop", mirror_stop)

    async with tv_server, TestServer(app) as server, asyncio.timeout(15):
        with MockAndroidTV() as tv, _pair_and_start(
            tmp_path, tv,
            CATHODE_INSPECTION_URL=str(server.make_url("/")),
            CATHODE_INSPECTION_TOKEN=bridge_token,
            CATHODE_MIRROR_PORT=str(mirror_port),
            CATHODE_HISTORY="off",
        ) as gw:
            for _ in range(100):
                if any("mirror UI listening on" in line for line in gw.stderr_lines):
                    break
                await asyncio.sleep(0.03)
            else:
                pytest.fail(f"mirror relay did not start: {gw.stderr_lines}")

            base = f"http://127.0.0.1:{mirror_port}"
            async with aiohttp.ClientSession() as http_sess:
                async with http_sess.get(f"{base}/") as resp:
                    assert resp.status == 200
                    body = await resp.text()
                    assert "Cathode Mirror" in body and "VideoEncoder" in body

                # Unauthenticated WebSocket start must be rejected.
                async with http_sess.ws_connect(f"ws://127.0.0.1:{mirror_port}/ws") as ws:
                    await ws.send_json({"type": "start", "token": "wrong", "width": 1280, "height": 720, "fps": 60})
                    msg = await ws.receive_json()
                    assert msg == {"type": "error", "error": "unauthorized"}

                assert starts == []

                # Authenticated session relays unfragmented + 3-fragment 200 KB binary WS frames
                # with an interleaved WS PING->PONG, plus CMIR PING->PONG.
                import base64
                import json as _json
                import os as _os

                def ws_send_raw(fin: bool, opcode: int, payload: bytes) -> bytes:
                    b0 = (0x80 if fin else 0x00) | opcode
                    hdr = bytearray([b0])
                    n = len(payload)
                    if n < 126:
                        hdr.append(0x80 | n)
                    elif n < 65536:
                        hdr.append(0x80 | 126)
                        hdr.extend(struct.pack(">H", n))
                    else:
                        hdr.append(0x80 | 127)
                        hdr.extend(struct.pack(">Q", n))
                    mask = _os.urandom(4)
                    hdr.extend(mask)
                    return bytes(hdr) + bytes(b ^ mask[i & 3] for i, b in enumerate(payload))

                async def ws_recv_raw(r: asyncio.StreamReader) -> tuple[int, bytes]:
                    b0, b1 = await r.readexactly(2)
                    op = b0 & 0x0F
                    length = b1 & 0x7F
                    if length == 126:
                        (length,) = struct.unpack(">H", await r.readexactly(2))
                    elif length == 127:
                        (length,) = struct.unpack(">Q", await r.readexactly(8))
                    return op, await r.readexactly(length)

                raw_r, raw_w = await asyncio.open_connection("127.0.0.1", mirror_port)
                ws_key = base64.b64encode(_os.urandom(16)).decode()
                raw_w.write((
                    f"GET /ws HTTP/1.1\r\n"
                    f"Host: 127.0.0.1:{mirror_port}\r\n"
                    f"Upgrade: websocket\r\n"
                    f"Connection: Upgrade\r\n"
                    f"Sec-WebSocket-Key: {ws_key}\r\n"
                    f"Sec-WebSocket-Version: 13\r\n\r\n"
                ).encode())
                await raw_w.drain()
                assert b"101 Switching Protocols" in await raw_r.readuntil(b"\r\n\r\n")

                start_bytes = _json.dumps({
                    "type": "start",
                    "token": gw.token,
                    "device": "default",
                    "codec": "avc",
                    "width": 1280,
                    "height": 720,
                    "fps": 60,
                }).encode()
                raw_w.write(ws_send_raw(True, 0x1, start_bytes))
                await raw_w.drain()
                op, ready_raw = await ws_recv_raw(raw_r)
                assert op == 0x1 and _json.loads(ready_raw) == {"type": "ready"}
                assert starts == [{"codec": "avc", "width": 1280, "height": 720, "fps": 60}]

                cfg = b"\x00\x00\x00\x01\x67\x42\x00\x1f"
                idr = b"\x00\x00\x00\x01\x65\x88\x84\x21"
                delta = b"\x00\x00\x00\x01\x41\x9a\x22\x33"
                audio_pcm = bytes(range(256))[:192] * 10  # 1,920 bytes (10ms stereo PCM16)
                big_idr = b"\x00\x00\x00\x01\x65" + bytes(range(256)) * 800  # 204,805 bytes
                big_pkt = cmir_pack(2, big_idr, 0, 250)
                c1, c2 = 65_536, 131_072

                raw_w.write(ws_send_raw(True, 0x2, cmir_pack(1, cfg, 0, 100)))
                raw_w.write(ws_send_raw(True, 0x2, cmir_pack(2, idr, 0, 200)))
                # 3-fragment binary message with interleaved WS PING control frame.
                raw_w.write(ws_send_raw(False, 0x2, big_pkt[:c1]))
                raw_w.write(ws_send_raw(False, 0x0, big_pkt[c1:c2]))
                raw_w.write(ws_send_raw(True, 0x9, b"midfrag"))
                raw_w.write(ws_send_raw(True, 0x0, big_pkt[c2:]))
                raw_w.write(ws_send_raw(True, 0x2, cmir_pack(3, delta, 0, 300)))
                raw_w.write(ws_send_raw(True, 0x2, cmir_pack(10, audio_pcm, 1, 350)))
                raw_w.write(ws_send_raw(True, 0x2, cmir_pack(5, b"", 0, 424242)))
                await raw_w.drain()

                ws_op, ws_pong = await ws_recv_raw(raw_r)
                assert ws_op == 0xA and ws_pong == b"midfrag"

                cmir_op, pong = await ws_recv_raw(raw_r)
                assert cmir_op == 0x2
                magic, ver, kind, _flags, pts, length = struct.unpack(">4sBBHQI", pong)
                assert (magic, ver, kind, pts, length) == (b"CMIR", 1, 6, 424242, 0)
                await asyncio.wait_for(tv_done.wait(), 3)
                raw_w.write(ws_send_raw(True, 0x2, cmir_pack(8, b"")))
                raw_w.write(ws_send_raw(True, 0x8, b""))
                await raw_w.drain()
                raw_w.close()
                await raw_w.wait_closed()

            await asyncio.wait_for(stops.wait(), 3)
            assert received_frames == [
                (1, 100, cfg),
                (2, 200, idr),
                (2, 250, big_idr),
                (3, 300, delta),
                (10, 350, audio_pcm),
                (5, 424242, b""),
            ]
        assert gw.proc.returncode == 0


async def test_mirror_tv_to_pc_end_to_end(tmp_path: Path) -> None:
    """Verifies TV -> PC relay: /mirror/tv/start, unmasked binary WS forwarding (200 KB), PING->PONG, REQUEST_IDR, and /mirror/tv/stop."""
    import base64
    import json as _json
    import os as _os
    import struct
    import aiohttp
    from aiohttp import web
    from aiohttp.test_utils import TestServer

    def cmir_pack(kind: int, payload: bytes = b"", flags: int = 0, pts_us: int = 0) -> bytes:
        return struct.pack(">4sBBHQI", b"CMIR", 1, kind, flags, pts_us, len(payload)) + payload

    async def cmir_read(reader: asyncio.StreamReader) -> tuple[int, int, int, bytes]:
        hdr = await reader.readexactly(20)
        magic, ver, kind, flags, pts_us, length = struct.unpack(">4sBBHQI", hdr)
        assert magic == b"CMIR" and ver == 1
        data = await reader.readexactly(length) if length else b""
        return kind, flags, pts_us, data

    def ws_send_raw(fin: bool, opcode: int, payload: bytes) -> bytes:
        hdr = bytearray([(0x80 if fin else 0x00) | opcode])
        n = len(payload)
        if n < 126:
            hdr.append(0x80 | n)
        elif n < 65536:
            hdr.append(0x80 | 126)
            hdr.extend(struct.pack(">H", n))
        else:
            hdr.append(0x80 | 127)
            hdr.extend(struct.pack(">Q", n))
        mask = _os.urandom(4)
        hdr.extend(mask)
        return bytes(hdr) + bytes(b ^ mask[i & 3] for i, b in enumerate(payload))

    async def ws_recv_raw(r: asyncio.StreamReader) -> tuple[int, bool, bytes]:
        b0, b1 = await r.readexactly(2)
        op = b0 & 0x0F
        masked = (b1 & 0x80) != 0
        length = b1 & 0x7F
        if length == 126:
            (length,) = struct.unpack(">H", await r.readexactly(2))
        elif length == 127:
            (length,) = struct.unpack(">Q", await r.readexactly(8))
        return op, masked, await r.readexactly(length)

    bridge_token = secrets.token_hex(32)
    session_token = secrets.token_hex(16)
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        mirror_port = s.getsockname()[1]

    cfg = b"\x00\x00\x00\x01\x67\x42\x00\x1f"
    big_idr = b"\x00\x00\x00\x01\x65" + bytes(range(256)) * 800  # 204,805 bytes
    delta = b"\x00\x00\x00\x01\x41\x9a\x22\x33"
    tv_audio_pcm = bytes(range(192)) * 10  # 1,920 bytes (10ms stereo PCM16)
    starts: list[dict[str, Any]] = []
    stops = asyncio.Event()
    saw_idr_req = asyncio.Event()

    async def handle_tv_sender(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            kind, _flags, _pts, auth = await cmir_read(reader)
            assert kind == 7 and auth == session_token.encode("ascii")
            writer.write(cmir_pack(1, cfg, 0, 100))
            writer.write(cmir_pack(2, big_idr, 0, 200))
            writer.write(cmir_pack(3, delta, 0, 300))
            writer.write(cmir_pack(10, tv_audio_pcm, 1, 350))
            await writer.drain()
            while True:
                try:
                    ck, _cf, cpts, _cd = await cmir_read(reader)
                except asyncio.IncompleteReadError:
                    break
                if ck == 5:  # PING -> PONG
                    writer.write(cmir_pack(6, b"", 0, cpts))
                    await writer.drain()
                elif ck == 4:
                    saw_idr_req.set()
                    break
        finally:
            writer.close()

    tv_server = await asyncio.start_server(handle_tv_sender, "127.0.0.1", 0)
    tv_tcp_port = tv_server.sockets[0].getsockname()[1]

    async def mirror_tv_start(request: web.Request) -> web.Response:
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        starts.append(await request.json())
        return web.json_response({"ok": True, "port": tv_tcp_port, "token": session_token})

    async def mirror_tv_stop(request: web.Request) -> web.Response:
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        stops.set()
        return web.json_response({"ok": True})

    app = web.Application()
    app.router.add_post("/mirror/tv/start", mirror_tv_start)
    app.router.add_post("/mirror/tv/stop", mirror_tv_stop)

    async with tv_server, TestServer(app) as server, asyncio.timeout(15):
        with MockAndroidTV() as tv, _pair_and_start(
            tmp_path, tv,
            CATHODE_INSPECTION_URL=str(server.make_url("/")),
            CATHODE_INSPECTION_TOKEN=bridge_token,
            CATHODE_MIRROR_PORT=str(mirror_port),
            CATHODE_HISTORY="off",
        ) as gw:
            for _ in range(100):
                if any("mirror UI listening on" in line for line in gw.stderr_lines):
                    break
                await asyncio.sleep(0.03)
            else:
                pytest.fail(f"mirror relay did not start: {gw.stderr_lines}")

            async with aiohttp.ClientSession() as http_sess:
                async with http_sess.get(f"http://127.0.0.1:{mirror_port}/") as resp:
                    body = await resp.text()
                    assert resp.status == 200 and "VideoDecoder" in body and "tvToPcPanel" in body

            raw_r, raw_w = await asyncio.open_connection("127.0.0.1", mirror_port)
            ws_key = base64.b64encode(_os.urandom(16)).decode()
            raw_w.write((
                f"GET /ws HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{mirror_port}\r\n"
                f"Upgrade: websocket\r\n"
                f"Connection: Upgrade\r\n"
                f"Sec-WebSocket-Key: {ws_key}\r\n"
                f"Sec-WebSocket-Version: 13\r\n\r\n"
            ).encode())
            await raw_w.drain()
            assert b"101 Switching Protocols" in await raw_r.readuntil(b"\r\n\r\n")

            raw_w.write(ws_send_raw(True, 0x1, _json.dumps({
                "type": "start",
                "mode": "tv_to_pc",
                "token": gw.token,
                "device": "default",
                "codec": "avc",
                "width": 1280,
                "height": 720,
                "fps": 60,
                "bitrate_bps": 8_000_000,
                "audio": True,
            }).encode()))
            await raw_w.drain()
            op, masked, ready_raw = await ws_recv_raw(raw_r)
            assert op == 0x1 and not masked
            assert _json.loads(ready_raw) == {"type": "ready", "mode": "tv_to_pc"}
            assert starts == [{
                "codec": "avc",
                "width": 1280,
                "height": 720,
                "fps": 60,
                "bitrate_bps": 8_000_000,
                "audio": True,
            }]

            got = []
            for _ in range(4):
                op, masked, data = await ws_recv_raw(raw_r)
                assert op == 0x2 and not masked
                magic, ver, kind, _flags, pts, length = struct.unpack(">4sBBHQI", data[:20])
                assert magic == b"CMIR" and ver == 1 and length == len(data) - 20
                got.append((kind, pts, data[20:]))

            assert got == [(1, 100, cfg), (2, 200, big_idr), (3, 300, delta), (10, 350, tv_audio_pcm)]

            raw_w.write(ws_send_raw(True, 0x2, cmir_pack(5, b"", 0, 999999)))
            await raw_w.drain()
            op, masked, pong = await ws_recv_raw(raw_r)
            assert op == 0x2 and not masked
            assert struct.unpack(">4sBBHQI", pong) == (b"CMIR", 1, 6, 0, 999999, 0)

            raw_w.write(ws_send_raw(True, 0x2, cmir_pack(4, b"", 0, 0)))
            await raw_w.drain()
            await asyncio.wait_for(saw_idr_req.wait(), 3)

            raw_w.write(ws_send_raw(True, 0x2, cmir_pack(8, b"", 0, 0)))
            raw_w.write(ws_send_raw(True, 0x8, b""))
            await raw_w.drain()
            raw_w.close()
            await raw_w.wait_closed()
            await asyncio.wait_for(stops.wait(), 3)
        assert gw.proc.returncode == 0


async def test_mirror_browser_control_end_to_end(tmp_path: Path) -> None:
    """Verifies standalone /api/* control endpoints and in-band WS control during TV -> PC streaming."""
    import base64
    import json as _json
    import os as _os
    import struct
    import aiohttp
    from aiohttp import web
    from aiohttp.test_utils import TestServer

    def cmir_pack(kind: int, payload: bytes = b"", flags: int = 0, pts_us: int = 0) -> bytes:
        return struct.pack(">4sBBHQI", b"CMIR", 1, kind, flags, pts_us, len(payload)) + payload

    async def cmir_read(reader: asyncio.StreamReader) -> tuple[int, int, int, bytes]:
        hdr = await reader.readexactly(20)
        magic, ver, kind, flags, pts_us, length = struct.unpack(">4sBBHQI", hdr)
        assert magic == b"CMIR" and ver == 1
        data = await reader.readexactly(length) if length else b""
        return kind, flags, pts_us, data

    def ws_send_raw(fin: bool, opcode: int, payload: bytes) -> bytes:
        hdr = bytearray([(0x80 if fin else 0x00) | opcode])
        n = len(payload)
        if n < 126:
            hdr.append(0x80 | n)
        elif n < 65536:
            hdr.append(0x80 | 126)
            hdr.extend(struct.pack(">H", n))
        else:
            hdr.append(0x80 | 127)
            hdr.extend(struct.pack(">Q", n))
        mask = _os.urandom(4)
        hdr.extend(mask)
        return bytes(hdr) + bytes(b ^ mask[i & 3] for i, b in enumerate(payload))

    async def ws_recv_raw(r: asyncio.StreamReader) -> tuple[int, bool, bytes]:
        b0, b1 = await r.readexactly(2)
        op = b0 & 0x0F
        masked = (b1 & 0x80) != 0
        length = b1 & 0x7F
        if length == 126:
            (length,) = struct.unpack(">H", await r.readexactly(2))
        elif length == 127:
            (length,) = struct.unpack(">Q", await r.readexactly(8))
        return op, masked, await r.readexactly(length)

    bridge_token = secrets.token_hex(32)
    session_token = secrets.token_hex(16)
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        mirror_port = s.getsockname()[1]

    taps: list[dict[str, Any]] = []
    launches: list[dict[str, Any]] = []
    stops = asyncio.Event()
    cfg = b"\x00\x00\x00\x01\x67\x42\x00\x2a"
    idr = b"\x00\x00\x00\x01\x65\x88\x84"
    sample_apps = [{"packageName": "com.nuvio.tv", "label": "Nuvio", "leanback": True, "schemes": ["nuvio"]}]

    async def handle_tv_sender(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            kind, _flags, _pts, auth = await cmir_read(reader)
            assert kind == 7 and auth == session_token.encode("ascii")
            writer.write(cmir_pack(1, cfg, 0, 100))
            writer.write(cmir_pack(2, idr, 0, 200))
            await writer.drain()
            while True:
                try:
                    await cmir_read(reader)
                except asyncio.IncompleteReadError:
                    break
        finally:
            writer.close()

    tv_server = await asyncio.start_server(handle_tv_sender, "127.0.0.1", 0)
    tv_tcp_port = tv_server.sockets[0].getsockname()[1]

    async def mirror_tv_start(request: web.Request) -> web.Response:
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        return web.json_response({"ok": True, "port": tv_tcp_port, "token": session_token})

    async def mirror_tv_stop(request: web.Request) -> web.Response:
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        stops.set()
        return web.json_response({"ok": True})

    async def bridge_apps(request: web.Request) -> web.Response:
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        return web.json_response(sample_apps)

    async def bridge_tap(request: web.Request) -> web.Response:
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        taps.append(await request.json())
        return web.json_response({"ok": True})

    async def bridge_launch(request: web.Request) -> web.Response:
        assert request.headers["Authorization"] == f"Bearer {bridge_token}"
        launches.append(await request.json())
        return web.json_response({"ok": True})

    app = web.Application()
    app.router.add_post("/mirror/tv/start", mirror_tv_start)
    app.router.add_post("/mirror/tv/stop", mirror_tv_stop)
    app.router.add_get("/apps", bridge_apps)
    app.router.add_post("/tap", bridge_tap)
    app.router.add_post("/launch", bridge_launch)

    async with tv_server, TestServer(app) as server, asyncio.timeout(15):
        with MockAndroidTV() as tv, _pair_and_start(
            tmp_path, tv,
            CATHODE_INSPECTION_URL=str(server.make_url("/")),
            CATHODE_INSPECTION_TOKEN=bridge_token,
            CATHODE_MIRROR_PORT=str(mirror_port),
            CATHODE_HISTORY="off",
        ) as gw:
            sess = tv.wait_for_api_ready(min_session_index=1, timeout=5.0)
            for _ in range(100):
                if any("mirror UI listening on" in line for line in gw.stderr_lines):
                    break
                await asyncio.sleep(0.03)
            else:
                pytest.fail(f"mirror relay did not start: {gw.stderr_lines}")

            base = f"http://127.0.0.1:{mirror_port}"
            auth = {"Authorization": f"Bearer {gw.token}"}

            async with aiohttp.ClientSession() as http_sess:
                # HTML exposes Remote tab & control panel
                async with http_sess.get(f"{base}/") as r:
                    html = await r.text()
                    assert r.status == 200 and "remotePanel" in html and "tabRemote" in html

                # Unauthenticated rejected with 401
                async with http_sess.get(f"{base}/api/state") as r:
                    assert r.status == 401
                async with http_sess.get(f"{base}/api/apps") as r:
                    assert r.status == 401
                async with http_sess.post(f"{base}/api/control", json={"type": "key", "key": "HOME"}) as r:
                    assert r.status == 401

                # Untrusted Origin rejected with 403
                async with http_sess.post(
                    f"{base}/api/control",
                    headers={**auth, "Origin": "https://evil.example"},
                    json={"type": "key", "key": "HOME"},
                ) as r:
                    assert r.status == 403

                # Authenticated standalone state & apps
                async with http_sess.get(f"{base}/api/state?device=default", headers=auth) as r:
                    assert r.status == 200
                    st = await r.json()
                    assert st["connected"] is True

                async with http_sess.get(f"{base}/api/apps?device=default", headers=auth) as r:
                    assert r.status == 200
                    apps_body = await r.json()
                    assert apps_body == {"ok": True, "apps": sample_apps}

                # Prepare IME counter for text injection
                tv.send_ime_batch_edit(sess, ime_counter=11, field_counter=7)
                tv.send_ping(sess, val1=55)
                await asyncio.to_thread(
                    sess.wait_for_messages,
                    lambda ms: any(m.HasField("remote_ping_response") and m.remote_ping_response.val1 == 55 for m in ms),
                    3.0,
                )

                # Standalone key, text+submit, tap, launch
                async with http_sess.post(f"{base}/api/control", headers=auth, json={"type": "key", "key": "DPAD_RIGHT"}) as r:
                    assert r.status == 200 and (await r.json())["ok"] is True
                async with http_sess.post(f"{base}/api/control", headers=auth, json={"type": "text", "text": "dune", "submit": True}) as r:
                    assert r.status == 200 and (await r.json())["ok"] is True
                async with http_sess.post(f"{base}/api/control", headers=auth, json={"type": "tap", "x": 0.25, "y": 0.75}) as r:
                    assert r.status == 200 and (await r.json())["ok"] is True
                async with http_sess.post(f"{base}/api/control", headers=auth, json={"type": "launch", "target": "com.nuvio.tv"}) as r:
                    assert r.status == 200 and (await r.json())["ok"] is True

                msgs = await asyncio.to_thread(
                    sess.wait_for_messages,
                    lambda ms: any(m.HasField("remote_ime_batch_edit") for m in ms)
                    and any(m.HasField("remote_key_inject") and m.remote_key_inject.key_code == RemoteKeyCode.KEYCODE_DPAD_RIGHT for m in ms)
                    and any(m.HasField("remote_key_inject") and m.remote_key_inject.key_code == RemoteKeyCode.KEYCODE_ENTER for m in ms),
                    3.0,
                )
                batch = next(m.remote_ime_batch_edit for m in msgs if m.HasField("remote_ime_batch_edit"))
                assert batch.edit_info[0].text_field_status.value == "dune"
                assert taps == [{"x": 0.25, "y": 0.75}]
                assert launches == [{"target": "com.nuvio.tv"}]

            # In-band WS control mid-stream during tv_to_pc without interrupting binary frames
            raw_r, raw_w = await asyncio.open_connection("127.0.0.1", mirror_port)
            ws_key = base64.b64encode(_os.urandom(16)).decode()
            raw_w.write((
                f"GET /ws HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{mirror_port}\r\n"
                f"Upgrade: websocket\r\n"
                f"Connection: Upgrade\r\n"
                f"Sec-WebSocket-Key: {ws_key}\r\n"
                f"Sec-WebSocket-Version: 13\r\n\r\n"
            ).encode())
            await raw_w.drain()
            assert b"101 Switching Protocols" in await raw_r.readuntil(b"\r\n\r\n")

            raw_w.write(ws_send_raw(True, 0x1, _json.dumps({
                "type": "start",
                "mode": "tv_to_pc",
                "token": gw.token,
                "device": "default",
                "codec": "avc",
                "width": 1280,
                "height": 720,
                "fps": 60,
                "bitrate_bps": 8_000_000,
            }).encode()))
            await raw_w.drain()
            op, masked, ready_raw = await ws_recv_raw(raw_r)
            assert op == 0x1 and _json.loads(ready_raw) == {"type": "ready", "mode": "tv_to_pc"}

            # Drain the 2 binary video frames first
            for _ in range(2):
                op, masked, _data = await ws_recv_raw(raw_r)
                assert op == 0x2 and not masked

            # Send key, tap, and apps over the active WS as text frames
            raw_w.write(ws_send_raw(True, 0x1, _json.dumps({"type": "key", "key": "DPAD_DOWN"}).encode()))
            raw_w.write(ws_send_raw(True, 0x1, _json.dumps({"type": "tap", "x": 0.5, "y": 0.5}).encode()))
            raw_w.write(ws_send_raw(True, 0x1, _json.dumps({"type": "apps"}).encode()))
            await raw_w.drain()

            op1, masked1, raw1 = await ws_recv_raw(raw_r)
            op2, masked2, raw2 = await ws_recv_raw(raw_r)
            assert op1 == 0x1 and not masked1 and op2 == 0x1 and not masked2
            j1, j2 = _json.loads(raw1), _json.loads(raw2)
            assert j1 == {"type": "control_result", "action": "tap", "ok": True, "payload": {"ok": True}}
            assert j2 == {"type": "apps", "payload": {"ok": True, "apps": sample_apps}}

            await asyncio.to_thread(
                sess.wait_for_messages,
                lambda ms: any(m.HasField("remote_key_inject") and m.remote_key_inject.key_code == RemoteKeyCode.KEYCODE_DPAD_DOWN for m in ms),
                3.0,
            )
            assert taps == [{"x": 0.25, "y": 0.75}, {"x": 0.5, "y": 0.5}]

            raw_w.write(ws_send_raw(True, 0x2, cmir_pack(8, b"", 0, 0)))
            raw_w.write(ws_send_raw(True, 0x8, b""))
            await raw_w.drain()
            raw_w.close()
            await raw_w.wait_closed()
            await asyncio.wait_for(stops.wait(), 3)
        assert gw.proc.returncode == 0
