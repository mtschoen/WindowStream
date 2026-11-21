"""Line-oriented console output shared by the latency analysis modules."""

from __future__ import annotations

import sys
from typing import TextIO


def emit(message: str = "", *, file: TextIO | None = None) -> None:
    """Write one line to stdout, or to ``file`` when given."""
    stream = file if file is not None else sys.stdout
    stream.write(message + "\n")
