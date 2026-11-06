import pytest

import timeline


def test_times_are_monotonic_and_match_frame_counts():
    rate = 22050
    counts = [22050, 11025, 44100]
    times = timeline.unit_times(counts, rate)

    assert times[0] == (0.0, 1.0)
    for (start, end), count in zip(times, counts):
        assert end - start == pytest.approx(count / rate, abs=1e-12)

    starts = [start for start, _ in times]
    assert starts == sorted(starts)
    assert all(b > a for a, b in zip(starts, starts[1:]))


def test_consecutive_units_share_a_boundary():
    times = timeline.unit_times([100, 200, 300], 1000)
    assert times[0][1] == times[1][0]
    assert times[1][1] == times[2][0]
    assert times[-1][1] == pytest.approx(0.6)


def test_chapter_bounds_span_their_units():
    # 1000/2000/3000/4000 frames at 1000 Hz = 1 s + 2 s + 3 s + 4 s.
    times = timeline.unit_times([1000, 2000, 3000, 4000], 1000)
    assert timeline.chapter_bounds(times, [0, 0, 1, 1]) == [
        (0, 0.0, 3.0),
        (1, 3.0, 10.0),
    ]


def test_chapter_bounds_follow_first_appearance():
    times = timeline.unit_times([500, 500, 500], 1000)
    assert timeline.chapter_bounds(times, [2, 0, 2]) == [
        (2, 0.0, 1.5),
        (0, 0.5, 1.0),
    ]


def test_zero_length_unit_does_not_advance_time():
    times = timeline.unit_times([100, 0, 100], 1000)
    assert times[1] == (0.1, 0.1)
    assert times[2][0] == 0.1
    starts = [start for start, _ in times]
    assert starts == sorted(starts)


def test_empty_input():
    assert timeline.unit_times([], 22050) == []
    assert timeline.chapter_bounds([], []) == []
    assert timeline.total_duration([]) == 0.0


def test_rejects_bad_sample_rate():
    with pytest.raises(ValueError):
        timeline.unit_times([1], 0)
    with pytest.raises(ValueError):
        timeline.unit_times([1], -22050)


def test_rejects_negative_frames():
    with pytest.raises(ValueError):
        timeline.unit_times([10, -1], 22050)


def test_rejects_mismatched_chapter_labels():
    with pytest.raises(ValueError):
        timeline.chapter_bounds([(0.0, 1.0)], [0, 1])
