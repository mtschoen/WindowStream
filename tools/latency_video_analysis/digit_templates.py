"""Rendered digit templates used for normalized cross-correlation recognition."""

from __future__ import annotations

import os
import sys
from dataclasses import dataclass, field
from typing import Optional

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

from latency_video_analysis.console_output import emit

# Font search order matches latency-clock.html CSS:
#   'Cascadia Mono', 'Consolas', 'Menlo', monospace
_FONT_CANDIDATES = [
    r"C:\Windows\Fonts\CascadiaMono.ttf",
    r"C:\Windows\Fonts\consola.ttf",
    r"C:\Windows\Fonts\cour.ttf",  # Courier New fallback
]

# Template heights to generate (pixels). Green-mode digits are ~30-120px tall;
# white timestamp digits can be 140-200px. We generate templates across a wide
# range and let NCC pick the best scale.
_TEMPLATE_HEIGHTS = [20, 28, 36, 44, 52, 64, 80, 100, 120, 150, 180]


def _find_font_path() -> Optional[str]:
    for candidate in _FONT_CANDIDATES:
        if os.path.exists(candidate):
            return candidate
    return None


def _render_digit(digit: str, font: ImageFont.FreeTypeFont, height: int) -> np.ndarray:
    """Render a single digit as a tight-cropped white-on-black image at the
    given target height."""
    canvas_size = height * 3
    image = Image.new("L", (canvas_size, canvas_size), 0)
    draw = ImageDraw.Draw(image)
    if hasattr(font, "getbbox"):
        bounding_box = font.getbbox(digit)
        glyph_width = bounding_box[2] - bounding_box[0]
        glyph_height = bounding_box[3] - bounding_box[1]
    else:
        glyph_width, glyph_height = draw.textsize(digit, font=font)
    x_position = (canvas_size - glyph_width) // 2
    y_position = (canvas_size - glyph_height) // 2
    draw.text((x_position, y_position), digit, font=font, fill=255)

    array = np.array(image)
    coordinates = np.argwhere(array > 0)
    if coordinates.size == 0:
        return np.zeros((height, height // 2), dtype=np.uint8)
    y_min, x_min = coordinates.min(axis=0)
    y_max, x_max = coordinates.max(axis=0) + 1
    cropped = array[y_min:y_max, x_min:x_max]

    scale = height / cropped.shape[0]
    target_width = max(1, int(cropped.shape[1] * scale))
    resized = cv2.resize(cropped, (target_width, height), interpolation=cv2.INTER_AREA)
    _, binarized = cv2.threshold(resized, 80, 255, cv2.THRESH_BINARY)
    return binarized


@dataclass
class DigitTemplates:
    """Pre-rendered digit templates at multiple scales."""

    templates: dict[int, dict[str, np.ndarray]] = field(default_factory=dict)
    heights: list[int] = field(default_factory=list)

    @classmethod
    def generate(cls) -> "DigitTemplates":
        font_path = _find_font_path()
        if font_path is None:
            emit(
                "Warning: No monospace font found; using Pillow default.",
                file=sys.stderr,
            )

        result = cls()
        result.heights = list(_TEMPLATE_HEIGHTS)

        for height in _TEMPLATE_HEIGHTS:
            font_size = int(height * 1.4)
            if font_path:
                try:
                    font = ImageFont.truetype(font_path, font_size)
                except IOError:
                    font = ImageFont.load_default()
            else:
                font = ImageFont.load_default()

            result.templates[height] = {}
            for digit in "0123456789":
                result.templates[height][digit] = _render_digit(digit, font, height)

        return result
