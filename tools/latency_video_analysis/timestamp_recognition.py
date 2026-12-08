"""Recognizes the older white HH:MM:SS.mmm timestamp layout."""

from __future__ import annotations

from typing import Optional

import cv2
import numpy as np

from latency_video_analysis.digit_recognition import recognize_digit
from latency_video_analysis.digit_templates import DigitTemplates

_WHITE_THRESHOLDS = [240, 220, 200, 180, 160]


def _build_white_mask(frame: np.ndarray, threshold: int) -> np.ndarray:
    """Build a binary mask of bright (white) pixels."""
    gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
    _, mask = cv2.threshold(gray, threshold, 255, cv2.THRESH_BINARY)
    kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (3, 3))
    mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, kernel)
    return mask


def _deduplicate_digit_rects(
    rects: list[tuple[int, int, int, int, int]],
) -> list[tuple[int, int, int, int, int]]:
    """Remove overlapping bounding rects (e.g. inner/outer of '0', '6', '8').

    For rects with >50% horizontal overlap, keeps the one with larger area.
    """
    if not rects:
        return []
    sorted_rects = sorted(rects, key=lambda r: r[0])
    result = [sorted_rects[0]]
    for rect in sorted_rects[1:]:
        x, _y, w, _h, a = rect
        previous_x, _, previous_w, _, previous_a = result[-1]
        x_overlap = max(
            0,
            min(x + w, previous_x + previous_w) - max(x, previous_x),
        )
        if x_overlap > min(w, previous_w) * 0.5:
            # Overlapping — keep the one with larger area
            if a > previous_a:
                result[-1] = rect
        else:
            result.append(rect)
    return result


def _find_digit_row_in_mask(
    mask: np.ndarray,
) -> list[tuple[int, int, int, int, int]]:
    """Find the best row of digit-sized contours in a white mask.

    Uses RETR_LIST (not RETR_EXTERNAL) to find contours inside larger
    bright regions (e.g. digits inside a monitor bezel area).
    Filters by size and aspect ratio, deduplicates overlaps, then
    picks the y-group closest to 9 contours (HH:MM:SS.mmm = 9 digits).

    Returns list of (x, y, w, h, area) sorted left-to-right.
    """
    contours, _ = cv2.findContours(
        mask,
        cv2.RETR_LIST,
        cv2.CHAIN_APPROX_SIMPLE,
    )

    # Filter to digit-like contours: portrait orientation, reasonable size
    digit_rects: list[tuple[int, int, int, int, int]] = []
    for contour in contours:
        x, y, w, h = cv2.boundingRect(contour)
        area = cv2.contourArea(contour)
        if h >= 40 and w >= 10 and area >= 300:
            aspect = w / h
            if 0.15 <= aspect <= 0.90:
                digit_rects.append((x, y, w, h, area))

    if not digit_rects:
        return []

    digit_rects = _deduplicate_digit_rects(digit_rects)

    # Group by y-center proximity
    digit_rects.sort(key=lambda r: r[1] + r[3] // 2)
    groups: list[list[tuple[int, int, int, int, int]]] = [[digit_rects[0]]]
    for rect in digit_rects[1:]:
        previous = groups[-1][-1]
        previous_y_center = previous[1] + previous[3] // 2
        current_y_center = rect[1] + rect[3] // 2
        if abs(current_y_center - previous_y_center) < max(previous[3], rect[3]):
            groups[-1].append(rect)
        else:
            groups.append([rect])

    # Pick the group closest to 9 digits (HH:MM:SS.mmm)
    best_group: Optional[list[tuple[int, int, int, int, int]]] = None
    best_difference = float("inf")
    for group in groups:
        difference = abs(len(group) - 9)
        if difference < best_difference:
            best_difference = difference
            best_group = group

    if best_group is None:
        return []
    return sorted(best_group, key=lambda r: r[0])


def _parse_timestamp_to_milliseconds(digits: list[str]) -> Optional[int]:
    """Parse 9 digits (HHMMSS mmm) into milliseconds since midnight."""
    if len(digits) != 9:
        return None
    try:
        hours = int(digits[0] + digits[1])
        minutes = int(digits[2] + digits[3])
        seconds = int(digits[4] + digits[5])
        millis = int(digits[6] + digits[7] + digits[8])
    except ValueError:
        return None
    if hours > 23 or minutes > 59 or seconds > 59 or millis > 999:
        return None
    return hours * 3600000 + minutes * 60000 + seconds * 1000 + millis


def milliseconds_to_timestamp_string(milliseconds: int) -> str:
    """Format milliseconds since midnight as HH:MM:SS.mmm."""
    hours = milliseconds // 3600000
    remainder = milliseconds % 3600000
    minutes = remainder // 60000
    remainder = remainder % 60000
    seconds = remainder // 1000
    millis = remainder % 1000
    return f"{hours:02d}:{minutes:02d}:{seconds:02d}.{millis:03d}"


def recognize_timestamp_in_region(
    frame_region: np.ndarray,
    templates: DigitTemplates,
) -> tuple[Optional[int], float]:
    """Recognize a wall-clock timestamp (HH:MM:SS.mmm) in a frame region.

    Tries multiple white thresholds adaptively, picking the one that
    produces exactly 9 digit contours with highest recognition confidence.

    Returns (milliseconds_since_midnight, avg_confidence) or (None, 0.0).
    """
    best_milliseconds: Optional[int] = None
    best_confidence: float = 0.0

    for threshold in _WHITE_THRESHOLDS:
        mask = _build_white_mask(frame_region, threshold)
        digit_rects = _find_digit_row_in_mask(mask)

        if len(digit_rects) != 9:
            continue

        # Recognize each digit
        digits: list[str] = []
        confidences: list[float] = []
        for x, y, w, h, _ in digit_rects:
            crop = mask[y : y + h, x : x + w]
            digit_char, confidence = recognize_digit(
                crop, templates, primary_font_only=True
            )
            digits.append(digit_char)
            confidences.append(confidence)

        # Lower threshold than green mode: the timestamp structure
        # (valid HH:MM:SS.mmm) provides strong validation that frame
        # numbers lack, so we can tolerate lower per-digit confidence.
        digit_string = "".join(
            d if c > 0.15 else "?" for d, c in zip(digits, confidences)
        )
        if "?" in digit_string:
            continue

        milliseconds = _parse_timestamp_to_milliseconds(list(digit_string))
        if milliseconds is None:
            continue

        average_confidence = sum(confidences) / len(confidences)
        if average_confidence > best_confidence:
            best_milliseconds = milliseconds
            best_confidence = average_confidence

    return (best_milliseconds, best_confidence)
