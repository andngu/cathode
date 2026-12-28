"""Hardware-free contract tests verifying pinned androidtvremote2==0.3.3 API."""

from __future__ import annotations

import importlib.metadata
import inspect
from typing import TYPE_CHECKING

import pytest
from androidtvremote2 import AndroidTVRemote, CannotConnect, ConnectionClosed, InvalidAuth
from androidtvremote2.certificate_generator import generate_selfsigned_cert
from androidtvremote2.remote import RemoteProtocol
from androidtvremote2.remotemessage_pb2 import RemoteKeyCode

from cathode_sidecar.certs import ensure_cert_pair
from cathode_sidecar.remote import AndroidTVRemoteAdapter

if TYPE_CHECKING:
    from pathlib import Path


def test_pinned_androidtvremote2_version() -> None:
    assert importlib.metadata.version("androidtvremote2") == "0.3.3"


def test_androidtvremote_constructor_and_methods() -> None:
    sig = inspect.signature(AndroidTVRemote.__init__)
    params = set(sig.parameters.keys())
    expected = {
        "self",
        "client_name",
        "certfile",
        "keyfile",
        "host",
        "api_port",
        "pair_port",
        "loop",
        "enable_ime",
        "enable_voice",
    }
    assert expected.issubset(params)

    for method_name in (
        "async_connect",
        "async_start_pairing",
        "async_finish_pairing",
        "async_get_name_and_mac",
        "disconnect",
        "send_key_command",
        "send_text",
        "send_launch_app_command",
        "add_is_on_updated_callback",
        "add_current_app_updated_callback",
        "add_volume_info_updated_callback",
    ):
        assert callable(getattr(AndroidTVRemote, method_name))

    for prop_name in ("is_on", "current_app", "volume_info"):
        assert isinstance(getattr(AndroidTVRemote, prop_name), property)

    assert issubclass(CannotConnect, Exception)
    assert issubclass(ConnectionClosed, Exception)
    assert issubclass(InvalidAuth, Exception)


def test_certificate_generator_and_keycodes() -> None:
    cert_pem, key_pem = generate_selfsigned_cert("CathodeTest")
    assert b"BEGIN CERTIFICATE" in cert_pem
    assert b"BEGIN RSA PRIVATE KEY" in key_pem or b"BEGIN PRIVATE KEY" in key_pem

    key_names = set(RemoteKeyCode.keys())
    for required in (
        "KEYCODE_DPAD_UP",
        "KEYCODE_DPAD_DOWN",
        "KEYCODE_DPAD_LEFT",
        "KEYCODE_DPAD_RIGHT",
        "KEYCODE_DPAD_CENTER",
        "KEYCODE_ENTER",
        "KEYCODE_HOME",
        "KEYCODE_BACK",
        "KEYCODE_POWER",
        "KEYCODE_MEDIA_PLAY_PAUSE",
    ):
        assert required in key_names


def test_remote_protocol_and_adapter_disconnected_guard(tmp_path: Path) -> None:
    cert_file = tmp_path / "certs" / "client.crt"
    key_file = tmp_path / "certs" / "client.key"
    ensure_cert_pair(cert_file, key_file, "CathodeTest")

    import asyncio

    loop = asyncio.new_event_loop()
    try:
        remote = AndroidTVRemote(
            client_name="CathodeTest",
            certfile=str(cert_file),
            keyfile=str(key_file),
            host="127.0.0.1",
            loop=loop,
        )
        assert hasattr(remote, "_remote_message_protocol")
        assert hasattr(remote, "_ssl_context")
        assert hasattr(RemoteProtocol, "connection_lost")

        adapter = AndroidTVRemoteAdapter(remote)
        assert adapter.is_transport_open() is False
        with pytest.raises(ConnectionClosed):
            adapter.send_key_command("KEYCODE_HOME")
        with pytest.raises(ConnectionClosed):
            adapter.send_text("hello")
        with pytest.raises(ConnectionClosed):
            adapter.send_launch_app_command("com.stremio.one")
    finally:
        loop.close()
