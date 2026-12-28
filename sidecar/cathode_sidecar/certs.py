"""Private certificate and key storage helpers for Android TV Remote v2."""

from __future__ import annotations

import os
import secrets
import stat
from pathlib import Path

from androidtvremote2.certificate_generator import generate_selfsigned_cert

DIR_MODE = 0o700
FILE_MODE = 0o600


class CertificateError(RuntimeError):
    """Raised when client certificate/key files are missing or unsafe."""


def _ensure_private_dir(directory: Path) -> None:
    """Create private storage without changing a caller's existing directory."""
    directory.mkdir(parents=True, exist_ok=True, mode=DIR_MODE)
    info = directory.stat()
    if info.st_uid != os.getuid() or stat.S_IMODE(info.st_mode) & 0o077:
        raise CertificateError(f"Use a dedicated private directory (mode 0700) for {directory}")


def _atomic_write_private(path: Path, data: bytes, mode: int = FILE_MODE) -> None:
    """Atomically write bytes to path with strict permissions from creation."""
    tmp_path = path.parent / f".{path.name}.{secrets.token_hex(8)}.tmp"
    fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, mode)
    try:
        os.fchmod(fd, mode)
        with os.fdopen(fd, "wb") as handle:
            fd = -1
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_path, path)
        os.chmod(path, mode)
    except BaseException:
        if fd >= 0:
            os.close(fd)
        try:
            tmp_path.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def ensure_cert_pair(
    cert_file: Path,
    key_file: Path,
    client_name: str,
    *,
    force: bool = False,
) -> bool:
    """Ensure client cert and key exist with private permissions (0700 dir, 0600 files).

    Returns True if a new certificate/key pair was generated, False if existing files were reused.
    """
    if cert_file.resolve() == key_file.resolve() or cert_file.is_symlink() or key_file.is_symlink():
        raise CertificateError("Use distinct certificate and key files without symlinks")
    cert_exists = cert_file.is_file()
    key_exists = key_file.is_file()

    if not force and cert_exists and key_exists:
        verify_cert_pair(cert_file, key_file, tighten_permissions=True)
        return False

    if not force and (cert_exists != key_exists):
        raise CertificateError(
            "Incomplete certificate pair found (only one of cert/key exists). "
            "Remove the orphaned file or pass --force-new-cert to regenerate."
        )

    for parent in {cert_file.parent, key_file.parent}:
        _ensure_private_dir(parent)
    cert_pem, key_pem = generate_selfsigned_cert(client_name)
    _atomic_write_private(key_file, key_pem, mode=FILE_MODE)
    _atomic_write_private(cert_file, cert_pem, mode=FILE_MODE)
    return True


def verify_cert_pair(
    cert_file: Path,
    key_file: Path,
    *,
    tighten_permissions: bool = False,
) -> None:
    """Validate that cert/key files exist, are non-empty, and do not expose private key perms."""
    if not cert_file.is_file() or not key_file.is_file():
        raise CertificateError(
            f"Missing paired certificate/key ({cert_file}, {key_file}). "
            "Run `cathode-sidecar pair --host <tv-ip>` first."
        )

    if cert_file.stat().st_size == 0 or key_file.stat().st_size == 0:
        raise CertificateError("Client certificate or private key file is empty.")

    key_mode = stat.S_IMODE(key_file.stat().st_mode)
    if key_mode & (stat.S_IRWXG | stat.S_IRWXO):
        if tighten_permissions:
            os.chmod(key_file, FILE_MODE)
        else:
            raise CertificateError(
                f"Private key {key_file} has overly permissive mode {oct(key_mode)}; "
                "expected 0o600 (run chmod 600)."
            )
