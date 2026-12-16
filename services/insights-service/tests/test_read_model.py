from datetime import UTC, date, datetime

import pytest

from insights_service.read_model import InvalidCursorError, Position, day_start, month_bounds


def test_cursor_round_trip_is_url_safe() -> None:
    position = Position(datetime(2026, 12, 10, 9, 30, 1, 123456, tzinfo=UTC), 42)
    encoded = position.encode()
    assert encoded.replace("-", "").replace("_", "").isalnum()
    assert Position.decode(encoded) == position


@pytest.mark.parametrize(
    "cursor",
    [
        "%%%",
        "bm90LWpzb24",  # "not-json"
        "e30",  # {}
        "eyJiIjogIjIwMjYtMTItMTAiLCAicyI6ICJ4In0",  # seq is a string
        "eyJiIjogIjIwMjYtMTItMTAiLCAicyI6IDF9",  # no time zone
        "eyJiIjogIjIwMjYtMTItMTBUMDA6MDA6MDArMDA6MDAiLCAicyI6IHRydWV9",  # seq is a bool
    ],
)
def test_bad_cursors(cursor: str) -> None:
    with pytest.raises(InvalidCursorError):
        Position.decode(cursor)


def test_month_bounds() -> None:
    assert month_bounds("2026-02") == (
        datetime(2026, 2, 1, tzinfo=UTC),
        datetime(2026, 3, 1, tzinfo=UTC),
    )
    assert month_bounds("2026-12")[1] == datetime(2027, 1, 1, tzinfo=UTC)


def test_day_start_is_utc_midnight() -> None:
    assert day_start(date(2026, 12, 1)) == datetime(2026, 12, 1, tzinfo=UTC)
