"""Keep sidecar tests off any TV configured in the developer's shell."""
import pytest


@pytest.fixture(autouse=True)
def isolate_inspection(monkeypatch):
    for key in ("URL", "TOKEN", "MODE", "DEVICE_SLUG"):
        monkeypatch.delenv("CATHODE_INSPECTION_" + key, raising=False)
