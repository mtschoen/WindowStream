"""Rendered digit templates used for normalized cross-correlation recognition."""

from __future__ import annotations

import os
import sys
from dataclasses import dataclass, field
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

from latency_video_analysis.console_output import emit

# Match both Windows fonts named by latency-clock.html, retaining CSS tie order.
_FONT_CANDIDATES = ("CascadiaMono.ttf", "consola.ttf")

# Template heights to generate (pixels). Green-mode digits are ~30-120px tall;
# white timestamp digits can be 140-200px. We generate templates across a wide
# range and let NCC pick the best scale.
_TEMPLATE_HEIGHTS = [20, 28, 36, 44, 52, 64, 80, 100, 120, 150, 180]


def _find_font_paths() -> list[Path]:
    windows_directory = os.environ.get("WINDIR")
    if not windows_directory:
        return []
    font_directory = Path(windows_directory) / "Fonts"
    candidates = [font_directory / name for name in _FONT_CANDIDATES]
    paths = [candidate for candidate in candidates if candidate.is_file()]
    fallback = font_directory / "cour.ttf"
    return paths or ([fallback] if fallback.is_file() else [])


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
    """Pre-rendered digit variants by scale, in blocks of ten per font."""

    templates: dict[int, list[tuple[str, np.ndarray]]] = field(default_factory=dict)
    heights: list[int] = field(default_factory=list)

    @classmethod
    def generate(cls) -> DigitTemplates:
        font_paths = _find_font_paths()
        if not font_paths:
            emit(
                "Warning: No monospace font found; using Pillow default.",
                file=sys.stderr,
            )

        result = cls()
        result.heights = list(_TEMPLATE_HEIGHTS)

        for height in _TEMPLATE_HEIGHTS:
            font_size = int(height * 1.4)
            fonts = []
            for font_path in font_paths:
                try:
                    fonts.append(ImageFont.truetype(font_path, font_size))
                except OSError:
                    continue
            if not fonts:
                fonts.append(ImageFont.load_default())

            result.templates[height] = [
                (digit, _render_digit(digit, font, height))
                for font in fonts
                for digit in "0123456789"
            ]

        return result
