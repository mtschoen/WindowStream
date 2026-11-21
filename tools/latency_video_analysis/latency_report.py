"""Console report and CSV output for per-frame latency results."""

from __future__ import annotations

import csv
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from latency_video_analysis.console_output import emit
from latency_video_analysis.frame_analysis import FrameResult
from latency_video_analysis.timestamp_recognition import (
    milliseconds_to_timestamp_string,
)


def _compute_frozen_indices(valid_pairs: list[FrameResult]) -> set[int]:
    """Detect frozen runs: decoded_frame identical across 3+ consecutive samples
    means the stream wasn't flowing yet (or froze)."""
    frozen_indices: set[int] = set()
    if len(valid_pairs) < 3:
        return frozen_indices
    run_start = 0
    for i in range(1, len(valid_pairs)):
        if valid_pairs[i].decoded_frame != valid_pairs[run_start].decoded_frame:
            if i - run_start >= 3:
                for j in range(run_start, i):
                    frozen_indices.add(valid_pairs[j].video_frame_index)
            run_start = i
    if len(valid_pairs) - run_start >= 3:
        for j in range(run_start, len(valid_pairs)):
            frozen_indices.add(valid_pairs[j].video_frame_index)
    return frozen_indices


def _filter_plausible(
    valid_pairs: list[FrameResult],
    is_timestamp_mode: bool,
    frozen_indices: set[int],
) -> list[FrameResult]:
    if is_timestamp_mode:
        return [
            r
            for r in valid_pairs
            if r.latency_milliseconds is not None
            and 0 <= r.latency_milliseconds <= 2000
            and r.video_frame_index not in frozen_indices
        ]
    return [
        r
        for r in valid_pairs
        if r.latency_frames is not None
        and 0 <= r.latency_frames <= 200
        and r.video_frame_index not in frozen_indices
    ]


@dataclass
class _QualityCounts:
    total: int
    source_recognized: int
    decoded_recognized: int
    valid_pairs: int
    frozen: int
    plausible: int


def _compute_quality_counts(
    results: list[FrameResult],
    valid_pairs: list[FrameResult],
    frozen_count: int,
    plausible: list[FrameResult],
) -> _QualityCounts:
    return _QualityCounts(
        total=len(results),
        source_recognized=sum(1 for r in results if r.source_frame is not None),
        decoded_recognized=sum(1 for r in results if r.decoded_frame is not None),
        valid_pairs=len(valid_pairs),
        frozen=frozen_count,
        plausible=len(plausible),
    )


def _print_quality_summary(
    input_path: Path,
    clock_rate: float,
    is_timestamp_mode: bool,
    counts: _QualityCounts,
) -> None:
    emit()
    emit("WindowStream Latency Analysis")
    emit("=" * 50)
    emit(f"Input:           {input_path.name}")
    emit(f"Frames analyzed: {counts.total}")
    if is_timestamp_mode:
        emit("Format:          White timestamps (HH:MM:SS.mmm)")
    else:
        emit(
            f"Clock rate:      {clock_rate:.1f} FPS "
            f"({1000.0 / clock_rate:.2f} ms/frame)"
        )
    emit()

    emit("OCR Quality:")
    if counts.total > 0:
        emit(
            f"  Source (top):    {counts.source_recognized}/{counts.total} recognized "
            f"({100.0 * counts.source_recognized / counts.total:.1f}%)"
        )
        emit(
            f"  Decoded (bottom): {counts.decoded_recognized}/{counts.total} recognized "
            f"({100.0 * counts.decoded_recognized / counts.total:.1f}%)"
        )
        emit(
            f"  Valid pairs:     {counts.valid_pairs}/{counts.total} "
            f"({100.0 * counts.valid_pairs / counts.total:.1f}%)"
        )
    if counts.frozen > 0:
        emit(f"  Frozen:          {counts.frozen} frames excluded (stream not flowing)")
    if counts.plausible < counts.valid_pairs - counts.frozen:
        outlier_count = counts.valid_pairs - counts.frozen - counts.plausible
        emit(
            f"  Outliers:        {outlier_count} frames excluded (implausible latency)"
        )
    emit()


def _print_unfiltered_pairs(
    valid_pairs: list[FrameResult], is_timestamp_mode: bool
) -> None:
    emit("No valid latency measurements. Check OCR quality above.")
    if not valid_pairs:
        return
    emit("\nAll valid pairs (unfiltered):")
    for result in valid_pairs[:20]:
        if is_timestamp_mode:
            source_string = (
                milliseconds_to_timestamp_string(result.source_frame)
                if result.source_frame is not None
                else "-"
            )
            decoded_string = (
                milliseconds_to_timestamp_string(result.decoded_frame)
                if result.decoded_frame is not None
                else "-"
            )
            emit(
                f"  frame {result.video_frame_index}: "
                f"src={source_string} dec={decoded_string} "
                f"lat={result.latency_milliseconds:.1f} ms"
            )
        else:
            emit(
                f"  frame {result.video_frame_index}: "
                f"src={result.source_frame} dec={result.decoded_frame} "
                f"lat={result.latency_frames}"
            )


def _print_latency_metrics(
    plausible: list[FrameResult],
    is_timestamp_mode: bool,
    latencies_milliseconds: np.ndarray,
) -> None:
    if not is_timestamp_mode:
        latencies_frames = np.array(
            [r.latency_frames for r in plausible if r.latency_frames is not None],
            dtype=np.float64,
        )
        if len(latencies_frames) > 0:
            emit("Latency Metrics (frames):")
            emit(f"  p0  (Min):       {np.min(latencies_frames):.0f}")
            emit(f"  p50 (Median):    {np.median(latencies_frames):.0f}")
            emit(f"  p95:             {np.percentile(latencies_frames, 95):.0f}")
            emit(f"  Max:             {np.max(latencies_frames):.0f}")
            emit(
                f"  Mean +/- Std:    {np.mean(latencies_frames):.1f} "
                f"+/- {np.std(latencies_frames):.1f}"
            )
            emit()

    emit("Latency Metrics (ms):")
    emit(f"  p0  (Min):       {np.min(latencies_milliseconds):.1f} ms")
    emit(f"  p50 (Median):    {np.median(latencies_milliseconds):.1f} ms")
    emit(f"  p95:             {np.percentile(latencies_milliseconds, 95):.1f} ms")
    emit(f"  Max:             {np.max(latencies_milliseconds):.1f} ms")
    emit(
        f"  Mean +/- Std:    {np.mean(latencies_milliseconds):.1f} "
        f"+/- {np.std(latencies_milliseconds):.1f} ms"
    )
    emit()


def _print_timeline_sample(
    plausible: list[FrameResult], is_timestamp_mode: bool
) -> None:
    sample_size = min(15, len(plausible))
    emit(f"Sample Timeline (first {sample_size} valid frames):")
    if is_timestamp_mode:
        emit(f"  {'Time':>8}  {'Source':>14}  {'Decoded':>14}  {'D ms':>10}")
        for result in plausible[:sample_size]:
            source_string = (
                milliseconds_to_timestamp_string(result.source_frame)
                if result.source_frame is not None
                else "-"
            )
            decoded_string = (
                milliseconds_to_timestamp_string(result.decoded_frame)
                if result.decoded_frame is not None
                else "-"
            )
            milliseconds_string = (
                f"{result.latency_milliseconds:.1f} ms"
                if result.latency_milliseconds is not None
                else "-"
            )
            emit(
                f"  {result.timestamp_seconds:7.2f}s  {source_string:>14}  "
                f"{decoded_string:>14}  {milliseconds_string:>10}"
            )
    else:
        emit(
            f"  {'Time':>8}  {'Source':>8}  {'Decoded':>8}  "
            f"{'D frames':>8}  {'D ms':>10}"
        )
        for result in plausible[:sample_size]:
            source_string = (
                str(result.source_frame) if result.source_frame is not None else "-"
            )
            decoded_string = (
                str(result.decoded_frame) if result.decoded_frame is not None else "-"
            )
            latency_string = (
                str(result.latency_frames) if result.latency_frames is not None else "-"
            )
            milliseconds_string = (
                f"{result.latency_milliseconds:.1f} ms"
                if result.latency_milliseconds is not None
                else "-"
            )
            emit(
                f"  {result.timestamp_seconds:7.2f}s  {source_string:>8}  "
                f"{decoded_string:>8}  {latency_string:>8}  "
                f"{milliseconds_string:>10}"
            )


def generate_report(
    results: list[FrameResult],
    input_path: Path,
    clock_rate: float,
) -> None:
    """Print the latency analysis report to stdout."""
    # Detect mode from the first result that has data
    is_timestamp_mode = any(r.format_mode == "timestamp" for r in results)

    # Valid pairs: have a latency measurement (frames or milliseconds)
    valid_pairs = [r for r in results if r.latency_milliseconds is not None]

    frozen_indices = _compute_frozen_indices(valid_pairs)
    frozen_count = sum(1 for r in valid_pairs if r.video_frame_index in frozen_indices)
    plausible = _filter_plausible(valid_pairs, is_timestamp_mode, frozen_indices)

    counts = _compute_quality_counts(results, valid_pairs, frozen_count, plausible)
    _print_quality_summary(input_path, clock_rate, is_timestamp_mode, counts)

    if not plausible:
        _print_unfiltered_pairs(valid_pairs, is_timestamp_mode)
        return

    latencies_milliseconds = np.array(
        [
            r.latency_milliseconds
            for r in plausible
            if r.latency_milliseconds is not None
        ],
        dtype=np.float64,
    )

    if len(latencies_milliseconds) == 0:
        emit("No valid latency measurements after filtering.")
        return

    _print_latency_metrics(plausible, is_timestamp_mode, latencies_milliseconds)
    _print_timeline_sample(plausible, is_timestamp_mode)


def write_csv(results: list[FrameResult], output_path: Path) -> None:
    """Write results to CSV."""
    with open(output_path, "w", newline="", encoding="utf-8") as csv_file:
        writer = csv.writer(csv_file)
        writer.writerow(
            [
                "video_frame",
                "timestamp_sec",
                "source_frame",
                "source_confidence",
                "decoded_frame",
                "decoded_confidence",
                "latency_frames",
                "latency_ms",
            ]
        )
        for result in results:
            writer.writerow(
                [
                    result.video_frame_index,
                    f"{result.timestamp_seconds:.3f}",
                    result.source_frame if result.source_frame is not None else "",
                    f"{result.source_confidence:.3f}",
                    result.decoded_frame if result.decoded_frame is not None else "",
                    f"{result.decoded_confidence:.3f}",
                    result.latency_frames if result.latency_frames is not None else "",
                    (
                        f"{result.latency_milliseconds:.2f}"
                        if result.latency_milliseconds is not None
                        else ""
                    ),
                ]
            )
    emit(f"\nCSV written: {output_path}")
