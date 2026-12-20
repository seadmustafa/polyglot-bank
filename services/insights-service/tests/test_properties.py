"""Property-based tests (Hypothesis): invariants checked against generated inputs."""

import string
from datetime import UTC, datetime, timedelta
from uuid import UUID

from hypothesis import given
from hypothesis import strategies as st

from insights_service.projection import entry_id
from insights_service.read_model import InvalidCursorError, Position, month_bounds

aware_datetimes = st.datetimes(
    min_value=datetime(2000, 1, 1), max_value=datetime(2100, 1, 1), timezones=st.just(UTC)
)


@given(booked_at=aware_datetimes, seq=st.integers(min_value=0, max_value=2**63 - 1))
def test_a_cursor_decodes_to_the_position_it_encodes(booked_at: datetime, seq: int) -> None:
    cursor = Position(booked_at, seq).encode()
    assert set(cursor) <= set(string.ascii_letters + string.digits + "-_")  # URL-safe, no padding
    assert Position.decode(cursor) == Position(booked_at, seq)


@given(st.text(max_size=300))
def test_any_other_text_is_refused_or_decodes_to_a_valid_position(cursor: str) -> None:
    # Cursors come from the browser: nothing in them may raise anything but InvalidCursorError,
    # and whatever does decode is a usable position.
    try:
        position = Position.decode(cursor)
    except InvalidCursorError:
        return
    assert isinstance(position.seq, int)
    assert position.booked_at.tzinfo is not None


@given(
    year=st.integers(min_value=2000, max_value=2099), month=st.integers(min_value=1, max_value=12)
)
def test_months_tile_time_without_gaps_or_overlaps(year: int, month: int) -> None:
    start, end = month_bounds(f"{year}-{month:02d}")
    assert start.tzinfo == UTC
    assert (start.day, start.hour, start.minute) == (1, 0, 0)
    assert timedelta(days=28) <= end - start <= timedelta(days=31)
    following = f"{year + (month == 12)}-{month % 12 + 1:02d}"
    assert month_bounds(following)[0] == end


@given(event_id=st.text(min_size=1, max_size=200), account=st.uuids(), other=st.uuids())
def test_entry_ids_are_stable_and_distinct(event_id: str, account: UUID, other: UUID) -> None:
    # A replayed event must book onto the same row (idempotence), while the two legs of a
    # transfer, or the same event on two accounts, must never collide.
    first_delivery = entry_id(event_id, account, "IN")
    replayed = entry_id(event_id, account, "IN")
    assert replayed == first_delivery
    assert entry_id(event_id, account, "OUT") != first_delivery
    if other != account:
        assert entry_id(event_id, other, "IN") != first_delivery
