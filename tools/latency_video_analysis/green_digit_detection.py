"""Green-channel segmentation: finds the frame-counter digit clusters in a frame."""

from __future__ import annotations

from dataclasses import dataclass

import cv2
import numpy as np

# Low green threshold: finds cluster locations (captures the glow halo)
GREEN_THRESHOLD_LOW = 50
GREEN_DOMINANCE_LOW = 15


# High green dominance requirement for all recognition thresholds
GREEN_DOMINANCE_HIGH = 20


def build_green_mask(
    frame: np.ndarray,
    threshold: int,
    dominance: int,
) -> np.ndarray:
    """Isolate green pixels with configurable thresholds."""
    blue, green, red = cv2.split(frame)
    green_int = green.astype(np.int16)
    red_int = red.astype(np.int16)
    blue_int = blue.astype(np.int16)

    mask = (
        (green > threshold)
        & ((green_int - red_int) > dominance)
        & ((green_int - blue_int) > dominance)
    ).astype(np.uint8) * 255

    kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (3, 3))
    mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, kernel)
    return mask


@dataclass
class DigitCluster:
    """A group of green digit pixels (one frame counter)."""

    x: int
    y: int
    width: int
    height: int
    label: str = ""  # "source" or "decoded"


def find_digit_clusters(
    green_mask_low: np.ndarray,
    frame_height: int,
) -> list[DigitCluster]:
    """Find the two frame-counter digit clusters using the low-threshold mask.

    Identifies clusters by grouping nearby contours by vertical proximity,
    then picking the two largest clusters that look like digit groups.
    """
    contours, _ = cv2.findContours(
        green_mask_low,
        cv2.RETR_EXTERNAL,
        cv2.CHAIN_APPROX_SIMPLE,
    )

    # Collect bounding rects of meaningful contours.
    # Filter aggressively: area >= 200 excludes noise specks (camera sensor
    # hot pixels, compression artifacts) that inflate cluster bounding boxes.
    rectangles: list[tuple[int, int, int, int, float]] = []
    for contour in contours:
        x, y, width, height = cv2.boundingRect(contour)
        area = cv2.contourArea(contour)
        if height >= 12 and area >= 200:
            rectangles.append((x, y, width, height, area))

    if not rectangles:
        return []

    # Sort by y-center for grouping
    rectangles.sort(key=lambda rectangle: rectangle[1] + rectangle[3] // 2)

    # Group contours into clusters by vertical proximity
    clusters_raw: list[list[tuple[int, int, int, int, float]]] = []
    current_cluster: list[tuple[int, int, int, int, float]] = [rectangles[0]]

    for rectangle in rectangles[1:]:
        previous = current_cluster[-1]
        previous_y_center = previous[1] + previous[3] // 2
        current_y_center = rectangle[1] + rectangle[3] // 2
        # Group if vertically close (within 2× the height of the taller contour)
        max_gap = max(60, max(previous[3], rectangle[3]) * 2)
        if abs(current_y_center - previous_y_center) < max_gap:
            current_cluster.append(rectangle)
        else:
            clusters_raw.append(current_cluster)
            current_cluster = [rectangle]
    clusters_raw.append(current_cluster)

    scored_clusters: list[tuple[DigitCluster, float]] = []
    for group in clusters_raw:
        x_min = min(r[0] for r in group)
        y_min = min(r[1] for r in group)
        x_max = max(r[0] + r[2] for r in group)
        y_max = max(r[1] + r[3] for r in group)
        total_area = sum(r[4] for r in group)

        width = x_max - x_min
        height = y_max - y_min
        if width < 15 or height < 8:
            continue

        cluster = DigitCluster(
            x=x_min,
            y=y_min,
            width=width,
            height=height,
        )
        scored_clusters.append((cluster, total_area))

    # Sort by total area (largest first) and take top 2
    scored_clusters.sort(key=lambda pair: pair[1], reverse=True)
    top_clusters = [cluster for cluster, _ in scored_clusters[:2]]

    # Sort by y-position: top = source (physical monitor), bottom = decoded
    # (XR spatial panel). The HMD camera sees the monitor above the virtual panel.
    top_clusters.sort(key=lambda cluster: cluster.y)

    if len(top_clusters) >= 2:
        top_clusters[0].label = "source"
        top_clusters[1].label = "decoded"
        return top_clusters[:2]
    elif len(top_clusters) == 1:
        if top_clusters[0].y < frame_height // 2:
            top_clusters[0].label = "source"
        else:
            top_clusters[0].label = "decoded"
        return top_clusters
    return []


def split_digits_by_projection(
    mask: np.ndarray,
) -> list[tuple[int, int]]:
    """Split a binary digit-group mask into individual digit x-ranges
    using vertical projection (column pixel counts).

    Gap-discovery-first: finds all significant gaps in the vertical
    projection, then derives digit count from gap count. No pre-estimated
    count needed.

    Returns list of (x_start, x_end) tuples, left-to-right.
    Falls back to equal-width slicing if no gaps are found.
    """
    if mask.size == 0:
        return []

    height, width = mask.shape[:2]
    column_sums = np.sum(mask, axis=0).astype(np.float64) / 255.0

    # Find active region
    active_columns = np.where(column_sums > 0)[0]
    if len(active_columns) == 0:
        return []

    first_active = int(active_columns[0])
    last_active = int(active_columns[-1])
    active_width = last_active - first_active + 1

    # Discover all gaps using a threshold relative to the max column density.
    # Columns with < 12% of the max pixel count are treated as gaps.
    max_col_sum = column_sums[first_active : last_active + 1].max()
    gap_threshold = max(1.0, max_col_sum * 0.12)

    gaps: list[tuple[int, int, int]] = []  # (start, end_inclusive, width)
    in_gap = False
    gap_start = 0

    for column_index in range(first_active, last_active + 1):
        if column_sums[column_index] < gap_threshold and not in_gap:
            in_gap = True
            gap_start = column_index
        elif column_sums[column_index] >= gap_threshold and in_gap:
            in_gap = False
            gap_width = column_index - gap_start
            # Require >= 2px wide and not touching the active region edges
            # (edge "gaps" are crop artifacts, not inter-digit spaces)
            if gap_width >= 2 and gap_start > first_active:
                gaps.append((gap_start, column_index - 1, gap_width))

    if gaps:
        # Use all discovered gaps to define digit boundaries.
        # Filter out very narrow gaps (< 40% of median gap width) that are
        # likely internal to a digit (e.g. the opening of a '4' or '6').
        gap_widths = sorted(g[2] for g in gaps)
        median_gap_width = gap_widths[len(gap_widths) // 2]
        minimum_gap_width = max(2, int(median_gap_width * 0.4))
        significant_gaps = [
            (start, end) for start, end, width in gaps if width >= minimum_gap_width
        ]

        if significant_gaps:
            digit_ranges: list[tuple[int, int]] = []
            previous_end = first_active
            for gap_start_column, gap_end_column in significant_gaps:
                digit_ranges.append((previous_end, gap_start_column))
                previous_end = gap_end_column + 1
            digit_ranges.append((previous_end, last_active + 1))

            # Sanity check: digit count should be 1-6
            if 1 <= len(digit_ranges) <= 6:
                return digit_ranges

    # Fallback: estimate digit count from aspect ratio and use equal slicing.
    # Monospace digit aspect ~0.6:1 width:height, with spacing ~0.75:1.
    aspect = active_width / max(1, height)
    estimated_count = max(1, min(6, round(aspect / 0.75)))
    digit_width = active_width / estimated_count
    return [
        (first_active + int(i * digit_width), first_active + int((i + 1) * digit_width))
        for i in range(estimated_count)
    ]
