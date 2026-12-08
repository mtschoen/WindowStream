#!/usr/bin/env python3
"""
WindowStream Latency Video Analyzer
====================================
Analyzes latency-clock screen recordings to measure end-to-end frame-level
latency between the host clock (source monitor, top of camera frame) and
the XR spatial panel (decoded view, bottom of camera frame).

Uses green-channel color segmentation and template matching — no neural
networks, no EasyOCR. Dependencies: opencv-python, numpy, Pillow.

The latency-clock HTML renders the frame counter in bright green (#0f0) on
black. This script isolates those green digits via adaptive thresholding:
a low-pass finds cluster locations through the glow, then each cluster
is independently tried at multiple high thresholds (200→120) to find the
level that best strips glow while preserving digit separation. Digit
recognition uses normalized cross-correlation against rendered font
templates.

Usage:
    python tools/analyze-latency-video.py <video_or_image>
    python tools/analyze-latency-video.py recording.mp4 --step 5 --output-csv results.csv
    python tools/analyze-latency-video.py frame.jpg  # single-frame mode
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from latency_video_analysis.console_output import emit
from latency_video_analysis.digit_templates import DigitTemplates
from latency_video_analysis.frame_analysis import process_image, process_video
from latency_video_analysis.latency_report import generate_report, write_csv


def parse_arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Analyze WindowStream latency-clock recordings.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    parser.add_argument(
        "input",
        type=str,
        help="Path to a .mp4 video or a .jpg/.png image.",
    )
    parser.add_argument(
        "--step",
        type=int,
        default=5,
        help="Process every Nth video frame (default: 5, ignored for images).",
    )
    parser.add_argument(
        "--clock-rate",
        type=float,
        default=165.0,
        help=(
            "Frame-counter rate in FPS "
            "(default: 165.0, matches latency-clock.html ?cap=165)."
        ),
    )
    parser.add_argument(
        "--output-csv",
        type=str,
        default=None,
        help="Write per-frame results to this CSV file.",
    )
    parser.add_argument(
        "--skip",
        type=float,
        default=0.0,
        help="Skip the first N seconds of video (default: 0).",
    )
    parser.add_argument(
        "--debug-dir",
        type=str,
        default=None,
        help=(
            "Write intermediate debug images "
            "(green masks, digit crops) to this directory."
        ),
    )
    return parser.parse_args()


def main() -> int:
    arguments = parse_arguments()

    input_path = Path(arguments.input)
    if not input_path.exists():
        emit(f"Error: {input_path} not found.", file=sys.stderr)
        return 1

    debug_directory = None
    if arguments.debug_dir:
        debug_directory = Path(arguments.debug_dir)
        debug_directory.mkdir(parents=True, exist_ok=True)

    emit("Generating digit templates...")
    templates = DigitTemplates.generate()
    template_count = sum(len(variants) for variants in templates.templates.values())
    emit(f"  {template_count} templates across {len(templates.heights)} scales")
    emit()

    # Detect input type
    suffix = input_path.suffix.lower()
    if suffix in (".mp4", ".mkv", ".avi", ".webm", ".mov"):
        results = process_video(
            input_path,
            templates,
            arguments.step,
            arguments.clock_rate,
            arguments.skip,
            debug_directory,
        )
    elif suffix in (".jpg", ".jpeg", ".png", ".bmp", ".tiff"):
        results = process_image(
            input_path,
            templates,
            arguments.clock_rate,
            debug_directory,
        )
    else:
        emit(f"Error: unrecognized file type '{suffix}'", file=sys.stderr)
        return 1

    if not results:
        emit("No frames analyzed.", file=sys.stderr)
        return 1

    generate_report(results, input_path, arguments.clock_rate)

    if arguments.output_csv:
        write_csv(results, Path(arguments.output_csv))

    return 0


if __name__ == "__main__":
    sys.exit(main())
