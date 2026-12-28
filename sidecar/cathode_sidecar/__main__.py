"""Module execution entry point (`python -m cathode_sidecar`)."""

from __future__ import annotations

import sys

from .cli import main

if __name__ == "__main__":
    sys.exit(main())
