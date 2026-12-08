"""Recognizes digits in green clusters by adaptive thresholding and template matching."""

from __future__ import annotations

from pathlib import Path

import cv2
import numpy as np

from latency_video_analysis.digit_templates import DigitTemplates
from latency_video_analysis.green_digit_detection import (
    GREEN_DOMINANCE_HIGH,
    DigitCluster,
    build_green_mask,
    split_digits_by_projection,
)

# Adaptive thresholds tried per cluster (high to low). Higher thresholds
# strip more glow but may lose dim pixels; lower thresholds preserve more
# but cause digit merging. We try high-to-low and pick the best result.
_ADAPTIVE_THRESHOLDS = [200, 180, 160, 140, 120]
_GLYPHS_PER_FONT = 10
_ALTERNATE_FONT_CONFIDENCE_MARGIN = 0.03


def recognize_digit(
    digit_image: np.ndarray,
    templates: DigitTemplates,
    *,
    primary_font_only: bool = False,
) -> tuple[str, float]:
    """Recognize a single digit from a binary mask crop.

    Returns (digit_char, confidence) where confidence is the NCC score [0, 1].
    """
    # Tight-crop to active pixels
    coordinates = np.argwhere(digit_image > 0)
    if coordinates.size == 0:
        return ("?", 0.0)
    y_min, x_min = coordinates.min(axis=0)
    y_max, x_max = coordinates.max(axis=0) + 1
    cropped = digit_image[y_min:y_max, x_min:x_max]

    if cropped.shape[0] < 3 or cropped.shape[1] < 2:
        return ("?", 0.0)

    best_digit = "?"
    best_score = -1.0

    for height in templates.heights:
        # Resize input to match template height
        scale = height / cropped.shape[0]
        target_width = max(1, int(cropped.shape[1] * scale))
        resized = cv2.resize(
            cropped, (target_width, height), interpolation=cv2.INTER_AREA
        )
        _, binarized = cv2.threshold(resized, 80, 255, cv2.THRESH_BINARY)

        variants = templates.templates[height]
        if primary_font_only:
            variants = variants[:_GLYPHS_PER_FONT]
        for digit_char, template in variants:
            template_height, template_width = template.shape[:2]
            compare_height = max(template_height, binarized.shape[0])
            compare_width = max(template_width, binarized.shape[1])

            # Pad both to same size, centered
            padded_input = np.zeros((compare_height, compare_width), dtype=np.uint8)
            padded_template = np.zeros((compare_height, compare_width), dtype=np.uint8)

            input_y = (compare_height - binarized.shape[0]) // 2
            input_x = (compare_width - binarized.shape[1]) // 2
            padded_input[
                input_y : input_y + binarized.shape[0],
                input_x : input_x + binarized.shape[1],
            ] = binarized

            template_y = (compare_height - template_height) // 2
            template_x = (compare_width - template_width) // 2
            padded_template[
                template_y : template_y + template_height,
                template_x : template_x + template_width,
            ] = template

            # Normalized cross-correlation
            input_float = padded_input.astype(np.float32)
            template_float = padded_template.astype(np.float32)

            input_norm = np.linalg.norm(input_float)
            template_norm = np.linalg.norm(template_float)
            if input_norm < 1e-6 or template_norm < 1e-6:
                continue
            score = float(
                np.sum(input_float * template_float) / (input_norm * template_norm)
            )

            if score > best_score:
                best_score = score
                best_digit = digit_char

    return (best_digit, best_score)


def _try_recognize_at_threshold(
    cluster: DigitCluster,
    frame: np.ndarray,
    threshold: int,
    templates: DigitTemplates,
) -> tuple[int | None, float, np.ndarray]:
    """Try to recognize digits within a cluster at a specific green threshold.

    Returns (frame_number, avg_confidence, cropped_mask).
    """
    mask_full = build_green_mask(frame, threshold, GREEN_DOMINANCE_HIGH)

    # Extract mask within cluster bounds (with padding for threshold drift)
    padding = 15
    y_start = max(0, cluster.y - padding)
    y_end = min(mask_full.shape[0], cluster.y + cluster.height + padding)
    x_start = max(0, cluster.x - padding)
    x_end = min(mask_full.shape[1], cluster.x + cluster.width + padding)

    mask = mask_full[y_start:y_end, x_start:x_end].copy()

    # Tight-crop to active pixels
    active_pixels = np.argwhere(mask > 0)
    if active_pixels.size == 0:
        return (None, 0.0, np.array([]))

    y_min, x_min = active_pixels.min(axis=0)
    y_max, x_max = active_pixels.max(axis=0) + 1
    mask = mask[y_min:y_max, x_min:x_max]

    if mask.shape[0] < 5 or mask.shape[1] < 5:
        return (None, 0.0, mask)

    # Split digits via vertical projection
    digit_ranges = split_digits_by_projection(mask)

    # Recognize each digit slice
    digits: list[str] = []
    confidences: list[float] = []

    for x_start_digit, x_end_digit in digit_ranges:
        digit_crop = mask[:, x_start_digit:x_end_digit]
        digit_char, confidence = recognize_digit(digit_crop, templates)
        digits.append(digit_char)
        confidences.append(confidence)

    if not digits or all(d == "?" for d in digits):
        return (None, 0.0, mask)

    # Reject digits below confidence threshold
    digit_string = "".join(d if c > 0.35 else "?" for d, c in zip(digits, confidences))
    if "?" in digit_string:
        return (None, 0.0, mask)

    try:
        frame_number = int(digit_string)
        average_confidence = sum(confidences) / len(confidences)
        return (frame_number, average_confidence, mask)
    except ValueError:
        return (None, 0.0, mask)


def _split_templates_by_font(templates: DigitTemplates) -> list[DigitTemplates]:
    variant_counts = [len(variants) for variants in templates.templates.values()]
    maximum_variants = max(max(variant_counts, default=0), _GLYPHS_PER_FONT)
    return [
        DigitTemplates(
            templates={
                height: variants[start_index : start_index + _GLYPHS_PER_FONT]
                for height, variants in templates.templates.items()
            },
            heights=templates.heights,
        )
        for start_index in range(0, maximum_variants, _GLYPHS_PER_FONT)
    ]


def _best_cluster_reading(
    cluster: DigitCluster,
    frame: np.ndarray,
    templates: DigitTemplates,
) -> tuple[int | None, float, np.ndarray | None]:
    best_number: int | None = None
    best_confidence: float = 0.0
    best_mask: np.ndarray | None = None

    for threshold in _ADAPTIVE_THRESHOLDS:
        frame_number, confidence, mask = _try_recognize_at_threshold(
            cluster,
            frame,
            threshold,
            templates,
        )
        if frame_number is not None and confidence > best_confidence:
            best_number = frame_number
            best_confidence = confidence
            best_mask = mask

    return (best_number, best_confidence, best_mask)


def recognize_cluster(
    cluster: DigitCluster,
    frame: np.ndarray,
    templates: DigitTemplates,
    debug_directory: Path | None = None,
    frame_index: int = 0,
) -> tuple[int | None, float]:
    """Recognize the frame number from a digit cluster.

    Tries multiple green thresholds adaptively (200 to 120) per font template
    set, keeping the first font's reading unless an alternate font improves
    whole-counter confidence beyond a small margin.
    """
    font_template_sets = _split_templates_by_font(templates)
    best_number, best_confidence, best_mask = _best_cluster_reading(
        cluster,
        frame,
        font_template_sets[0],
    )

    # When the first font found no reading, best_confidence is 0.0 and any
    # accepted alternate reading exceeds 0.35, so the same margin check promotes it.
    for alternate_templates in font_template_sets[1:]:
        alternate_number, alternate_confidence, alternate_mask = _best_cluster_reading(
            cluster,
            frame,
            alternate_templates,
        )
        if (
            alternate_number is not None
            and alternate_confidence
            > best_confidence + _ALTERNATE_FONT_CONFIDENCE_MARGIN
        ):
            best_number = alternate_number
            best_confidence = alternate_confidence
            best_mask = alternate_mask

    if debug_directory is not None and best_mask is not None and best_mask.size > 0:
        debug_path = (
            debug_directory / f"frame_{frame_index:06d}_{cluster.label}_mask_best.png"
        )
        cv2.imwrite(str(debug_path), best_mask)

    return (best_number, best_confidence)
