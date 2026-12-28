"""Tests for private client certificate and key storage."""

from __future__ import annotations

import os
import stat
from typing import TYPE_CHECKING

import pytest

from cathode_sidecar.certs import CertificateError, ensure_cert_pair, verify_cert_pair

if TYPE_CHECKING:
    from pathlib import Path


def test_ensure_cert_pair_creates_private_dir_and_files(tmp_path: Path) -> None:
    cert_dir = tmp_path / "private_certs"
    cert_file = cert_dir / "client.crt"
    key_file = cert_dir / "client.key"

    created = ensure_cert_pair(cert_file, key_file, "CathodeTest")
    assert created is True
    assert cert_file.is_file()
    assert key_file.is_file()
    assert stat.S_IMODE(cert_dir.stat().st_mode) == 0o700
    assert stat.S_IMODE(cert_file.stat().st_mode) == 0o600
    assert stat.S_IMODE(key_file.stat().st_mode) == 0o600
    assert b"BEGIN CERTIFICATE" in cert_file.read_bytes()
    assert b"PRIVATE KEY" in key_file.read_bytes()

    # Second call reuses existing files
    first_key = key_file.read_bytes()
    created_again = ensure_cert_pair(cert_file, key_file, "CathodeTest")
    assert created_again is False
    assert key_file.read_bytes() == first_key

    # Force regenerates
    forced = ensure_cert_pair(cert_file, key_file, "CathodeTest", force=True)
    assert forced is True
    assert key_file.read_bytes() != first_key


def test_ensure_cert_pair_rejects_orphaned_file_without_force(tmp_path: Path) -> None:
    cert_file = tmp_path / "client.crt"
    key_file = tmp_path / "client.key"
    cert_file.write_text("dummy", encoding="utf-8")

    with pytest.raises(CertificateError, match="Incomplete certificate pair"):
        ensure_cert_pair(cert_file, key_file, "CathodeTest")

    assert ensure_cert_pair(cert_file, key_file, "CathodeTest", force=True) is True


def test_verify_cert_pair_checks_existence_and_permissions(tmp_path: Path) -> None:
    cert_file = tmp_path / "client.crt"
    key_file = tmp_path / "client.key"

    with pytest.raises(CertificateError, match="Missing paired certificate"):
        verify_cert_pair(cert_file, key_file)

    ensure_cert_pair(cert_file, key_file, "CathodeTest")
    verify_cert_pair(cert_file, key_file)

    os.chmod(key_file, 0o644)
    with pytest.raises(CertificateError, match="overly permissive"):
        verify_cert_pair(cert_file, key_file)

    verify_cert_pair(cert_file, key_file, tighten_permissions=True)
    assert stat.S_IMODE(key_file.stat().st_mode) == 0o600


def test_custom_cert_paths_never_change_shared_directory_permissions(tmp_path: Path) -> None:
    shared = tmp_path / "shared"
    shared.mkdir()
    shared.chmod(0o755)
    with pytest.raises(CertificateError, match="private directory"):
        ensure_cert_pair(shared / "cert", shared / "key", "CathodeTest")
    assert stat.S_IMODE(shared.stat().st_mode) == 0o755
    assert not list(shared.iterdir())
    with pytest.raises(CertificateError, match="distinct"):
        ensure_cert_pair(tmp_path / "same", tmp_path / "same", "CathodeTest")
