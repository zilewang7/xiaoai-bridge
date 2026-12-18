#!/usr/bin/env python3
"""Direct-run compatibility entrypoint for `python3 client/vlm_agent.py`."""

from __future__ import annotations

import sys
from pathlib import Path

_CLIENT_DIR = str(Path(__file__).resolve().parent)
if _CLIENT_DIR not in sys.path:
    sys.path.insert(0, _CLIENT_DIR)

from xaibridge.vlm import VLMAgent, main, validate_action  # noqa: E402

__all__ = ["VLMAgent", "validate_action", "main"]

if __name__ == "__main__":
    sys.exit(main())
