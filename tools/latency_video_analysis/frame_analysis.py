"""Per-frame analysis and the video/image drivers that produce FrameResult rows."""

from __future__ import annotations

import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Optional

import cv2
import numpy as np

from latency_video_analysis.console_output import emit
from latency_video_analysis.digit_recognition import recognize_cluster
from latency_video_analysis.digit_templates import DigitTemplates
from latency_video_analysis.green_digit_detection import (
    GREEN_DOMINANCE_LOW,
    GREEN_THRESHOLD_LOW,
    build_green_mask,
    find_digit_clusters,
)
from latency_video_analysis.timestamp_recognition import recognize_timestamp_in_region


@dataclass
class FrameResult:
    """Result of analyzing one video frame."""

    video_frame_index: int
    timestamp_seconds: float
    source_frame: Optional[int] = None
    source_confidence: float = 0.0
    decoded_frame: Optional[int] = None
    decoded_confidence: float = 0.0
    latency_frames: Optional[int] = None
    latency_milliseconds: Optional[float] = None
    format_mode: str = "green"  # "green" or "timestamp"


def analyze_frame(
    frame: np.ndarray,
    templates: DigitTemplates,
    video_frame_index: int,
    timestamp_seconds: float,
    clock_rate: float,
    debug_directory: Optional[Path] = None,
) -> FrameResult:
    """Analyze a single video frame for latency measurement.

    Auto-detects format:
    1. Green mode (newer layout): bright green frame counters
    2. White timestamp mode (older layout): white HH:MM:SS.mmm clocks
    """
    result = FrameResult(
        video_frame_index=video_frame_index,
        timestamp_seconds=timestamp_seconds,
    )

    green_mask_low = build_green_mask(
        frame,
        GREEN_THRESHOLD_LOW,
        GREEN_DOMINANCE_LOW,
    )

    frame_height = frame.shape[0]

    if debug_directory is not None:
        cv2.imwrite(
            str(debug_directory / f"frame_{video_frame_index:06d}_mask_low.png"),
            green_mask_low,
        )

    clusters = find_digit_clusters(green_mask_low, frame_height)

    if len(clusters) >= 2:
        # Green mode: recognize frame counters
        result.format_mode = "green"
        for cluster in clusters:
            frame_number, confidence = recognize_cluster(
                cluster,
                frame,
                templates,
                debug_directory,
                video_frame_index,
            )
            if cluster.label == "source":
                result.source_frame = frame_number
                result.source_confidence = confidence
            elif cluster.label == "decoded":
                result.decoded_frame = frame_number
                result.decoded_confidence = confidence

        if result.source_frame is not None and result.decoded_frame is not None:
            result.latency_frames = result.source_frame - result.decoded_frame
            result.latency_milliseconds = result.latency_frames * (1000.0 / clock_rate)

    # Fall back to white timestamp mode if green mode didn't produce a pair.
    # This handles both "no green clusters found" and "green clusters found
    # but they were FRAME: text, not digit-only counters".
    if result.source_frame is None or result.decoded_frame is None:
        half = frame_height // 2
        source_region = frame[:half, :]
        decoded_region = frame[half:, :]

        source_milliseconds, source_confidence = recognize_timestamp_in_region(
            source_region, templates
        )
        decoded_milliseconds, decoded_confidence = recognize_timestamp_in_region(
            decoded_region, templates
        )

        if source_milliseconds is not None or decoded_milliseconds is not None:
            # White timestamp mode succeeded — override any partial green results
            result.format_mode = "timestamp"
            result.source_frame = source_milliseconds
            result.source_confidence = source_confidence
            result.decoded_frame = decoded_milliseconds
            result.decoded_confidence = decoded_confidence
            result.latency_frames = None  # not applicable

            if source_milliseconds is not None and decoded_milliseconds is not None:
                result.latency_milliseconds = float(
                    source_milliseconds - decoded_milliseconds
                )

    return result


def process_video(
    video_path: Path,
    templates: DigitTemplates,
    step: int,
    clock_rate: float,
    skip_seconds: float = 0.0,
    debug_directory: Optional[Path] = None,
) -> list[FrameResult]:
    """Process all sampled frames from a video file."""
    capture = cv2.VideoCapture(str(video_path))
    if not capture.isOpened():
        emit(f"Error: cannot open {video_path}", file=sys.stderr)
        return []

    total_frames = int(capture.get(cv2.CAP_PROP_FRAME_COUNT))
    frames_per_second = capture.get(cv2.CAP_PROP_FPS) or 30.0
    duration = total_frames / frames_per_second

    frames_to_process = total_frames // step
    emit(f"Video: {video_path.name}")
    emit(f"  {total_frames} frames, {frames_per_second:.1f} FPS, {duration:.1f}s")
    emit(f"  Sampling every {step}th frame -> {frames_to_process} frames to analyze")
    emit()

    results: list[FrameResult] = []
    frame_index = 0
    processed = 0

    while capture.isOpened():
        success, frame = capture.read()
        if not success:
            break

        if frame_index % step == 0:
            timestamp = frame_index / frames_per_second
            if timestamp < skip_seconds:
                frame_index += 1
                continue
            frame_result = analyze_frame(
                frame,
                templates,
                frame_index,
                timestamp,
                clock_rate,
                debug_directory,
            )
            results.append(frame_result)
            processed += 1

            # Progress indicator every 20 frames
            if processed % 20 == 0:
                emit(
                    f"  [{processed}/{frames_to_process}] "
                    f"t={timestamp:.1f}s "
                    f"src={frame_result.source_frame} "
                    f"dec={frame_result.decoded_frame} "
                    f"lat={frame_result.latency_frames}"
                )

        frame_index += 1

    capture.release()
    emit(f"  Done: {processed} frames analyzed")
    return results


def process_image(
    image_path: Path,
    templates: DigitTemplates,
    clock_rate: float,
    debug_directory: Optional[Path] = None,
) -> list[FrameResult]:
    """Process a single image file."""
    frame = cv2.imread(str(image_path))
    if frame is None:
        emit(f"Error: cannot read {image_path}", file=sys.stderr)
        return []

    emit(f"Image: {image_path.name} ({frame.shape[1]}x{frame.shape[0]})")
    result = analyze_frame(frame, templates, 0, 0.0, clock_rate, debug_directory)
    return [result]
