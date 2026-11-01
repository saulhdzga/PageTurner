"""Turn synthesized frame counts into wall-clock timings.

Pure functions: no I/O, no clock, no globals. Timings come from the PCM the
voice actually produced, never from a words-per-minute estimate or from
ffprobe, because those drift and the alignment file has to match the audio
sample-for-sample.

Seconds are computed as integer frame totals divided by the sample rate, so
consecutive units share an exact boundary instead of accumulating float error
across a thousand additions.
"""

from __future__ import annotations


def unit_times(frame_counts: list[int], sample_rate: int) -> list[tuple[float, float]]:
    """Return (start, end) in seconds for each unit, in order.

    A unit with zero frames is legal and yields start == end: the encoder can
    legitimately emit an empty WAV for a token that phonemizes to nothing, and
    pretending otherwise would shift every later timestamp.
    """
    if sample_rate <= 0:
        raise ValueError(f"sample rate must be positive, got {sample_rate}")

    times: list[tuple[float, float]] = []
    frames = 0
    for count in frame_counts:
        if count < 0:
            raise ValueError(f"frame count cannot be negative, got {count}")
        start = frames / sample_rate
        frames += count
        times.append((start, frames / sample_rate))
    return times


def chapter_bounds(
    times: list[tuple[float, float]], chapter_of: list[int]
) -> list[tuple[int, float, float]]:
    """Return (chapter, start, end) in order of first appearance.

    Chapters that contain no units are absent from the result; the caller knows
    which chapters it asked for and can fill the gaps.
    """
    if len(times) != len(chapter_of):
        raise ValueError(
            f"timeline has {len(times)} units but {len(chapter_of)} chapter labels"
        )

    order: list[int] = []
    bounds: dict[int, list[float]] = {}
    for (start, end), chapter in zip(times, chapter_of):
        if chapter not in bounds:
            order.append(chapter)
            bounds[chapter] = [start, end]
        else:
            bounds[chapter][0] = min(bounds[chapter][0], start)
            bounds[chapter][1] = max(bounds[chapter][1], end)

    return [(chapter, bounds[chapter][0], bounds[chapter][1]) for chapter in order]


def total_duration(times: list[tuple[float, float]]) -> float:
    """End of the last unit, or 0.0 when there are none."""
    return times[-1][1] if times else 0.0
