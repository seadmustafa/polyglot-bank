import inspect
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta

import pytest

from insights_service.broker import (
    DLQ_TOPIC,
    MAX_ATTEMPTS,
    RETRY_TOPIC,
    ProjectionConsumer,
    default_backoff,
    replay_dead_letters,
    to_message,
)
from insights_service.events import Message, PermanentError

NOW = datetime(2026, 12, 16, 12, 0, tzinfo=UTC)


@dataclass
class FakeRecord:
    topic: str = "ledger.events"
    partition: int = 0
    offset: int = 0
    timestamp: int = 0
    key: bytes | None = b'"acc"'
    value: bytes | None = b"{}"
    headers: Sequence[tuple[str, bytes | None]] = field(
        default_factory=lambda: [("id", b"e1"), ("eventType", b"FundsDeposited")]
    )


@dataclass
class FakeConsumer:
    polls: list[Mapping[object, Sequence[FakeRecord]]]
    commits: int = 0

    async def getmany(self, *, timeout_ms: int) -> Mapping[object, Sequence[FakeRecord]]:
        return self.polls.pop(0) if self.polls else {}

    async def commit(self) -> None:
        self.commits += 1


@dataclass
class FakeProducer:
    sent: list[tuple[str, bytes | None, bytes | None, dict[str, str]]] = field(default_factory=list)

    async def send_and_wait(
        self,
        topic: str,
        value: bytes | None = None,
        key: bytes | None = None,
        partition: int | None = None,
        timestamp_ms: int | None = None,
        headers: list[tuple[str, bytes]] | None = None,
    ) -> object:
        assert partition is None
        assert timestamp_ms is None
        self.sent.append((topic, value, key, {k: v.decode() for k, v in headers or []}))
        return None


class Recorder:
    def __init__(self, error: Exception | None = None) -> None:
        self.seen: list[Message] = []
        self.error = error

    async def __call__(self, message: Message) -> None:
        self.seen.append(message)
        if self.error:
            raise self.error


def consumer_for(
    records: list[FakeRecord], handler: Recorder, sleeps: list[float] | None = None
) -> tuple[ProjectionConsumer, FakeConsumer, FakeProducer]:
    fake = FakeConsumer([{"p0": records}])
    producer = FakeProducer()

    async def sleep(seconds: float) -> None:
        (sleeps if sleeps is not None else []).append(seconds)

    return (
        ProjectionConsumer(fake, producer, handler, now=lambda: NOW, sleep=sleep),
        fake,
        producer,
    )


@pytest.mark.anyio
async def test_applies_and_commits() -> None:
    handler = Recorder()
    consumer, fake, producer = consumer_for([FakeRecord(), FakeRecord(offset=1)], handler)
    assert await consumer.run_once() == 2
    assert [m.offset for m in handler.seen] == [0, 1]
    assert handler.seen[0].key == "acc"
    assert fake.commits == 1
    assert producer.sent == []


@pytest.mark.anyio
async def test_empty_poll_does_not_commit() -> None:
    consumer, fake, _ = consumer_for([], Recorder())
    assert await consumer.run_once() == 0
    assert fake.commits == 0


@pytest.mark.anyio
async def test_failure_goes_to_retry_with_backoff() -> None:
    consumer, fake, producer = consumer_for([FakeRecord()], Recorder(RuntimeError("db down")))
    await consumer.run_once()
    topic, value, key, headers = producer.sent[0]
    assert topic == RETRY_TOPIC
    assert (value, key) == (b"{}", b'"acc"')
    assert headers["x-attempt"] == "2"
    assert headers["x-original-topic"] == "ledger.events"
    assert headers["x-not-before"] == (NOW + timedelta(seconds=2)).isoformat()
    assert headers["x-error"] == "RuntimeError: db down"
    assert headers["id"] == "e1"
    assert fake.commits == 1


@pytest.mark.anyio
async def test_permanent_failure_goes_to_dlq_at_once() -> None:
    consumer, _, producer = consumer_for([FakeRecord()], Recorder(PermanentError("bad")))
    await consumer.run_once()
    assert producer.sent[0][0] == DLQ_TOPIC


@pytest.mark.anyio
async def test_last_attempt_goes_to_dlq_and_waits_for_not_before() -> None:
    sleeps: list[float] = []
    record = FakeRecord(
        topic=RETRY_TOPIC,
        headers=[
            ("id", b"e1"),
            ("x-attempt", str(MAX_ATTEMPTS).encode()),
            ("x-original-topic", b"ledger.events"),
            ("x-not-before", (NOW + timedelta(seconds=5)).isoformat().encode()),
            ("x-error", b"old"),
        ],
    )
    consumer, _, producer = consumer_for([record], Recorder(RuntimeError("still down")), sleeps)
    await consumer.run_once()
    assert sleeps == [5.0]
    topic, _, _, headers = producer.sent[0]
    assert topic == DLQ_TOPIC
    assert headers["x-attempt"] == str(MAX_ATTEMPTS + 1)
    assert headers["x-error"] == "RuntimeError: still down"


@pytest.mark.anyio
async def test_past_or_bad_not_before_does_not_wait() -> None:
    sleeps: list[float] = []
    records = [
        FakeRecord(headers=[("x-not-before", (NOW - timedelta(seconds=5)).isoformat().encode())]),
        FakeRecord(headers=[("x-not-before", b"soon")]),
    ]
    consumer, _, _ = consumer_for(records, Recorder(), sleeps)
    await consumer.run_once()
    assert sleeps == []


@pytest.mark.anyio
async def test_run_stops_when_asked() -> None:
    import asyncio

    stop = asyncio.Event()
    handler = Recorder()

    async def stop_after(message: Message) -> None:
        await handler(message)
        stop.set()

    fake = FakeConsumer([{"p0": [FakeRecord()]}])
    await ProjectionConsumer(fake, FakeProducer(), stop_after).run(stop)
    assert len(handler.seen) == 1


def test_backoff_grows_five_fold() -> None:
    assert [default_backoff(n).total_seconds() for n in (2, 3, 4)] == [2, 10, 50]


@pytest.mark.anyio
async def test_replay_sends_dead_letters_to_retry_as_first_attempt() -> None:
    dead = FakeRecord(
        topic=DLQ_TOPIC,
        headers=[("id", b"e1"), ("x-attempt", b"5"), ("x-error", b"boom")],
    )
    fake = FakeConsumer([{"p0": [dead]}, {}, {"p1": [dead]}])
    producer = FakeProducer()
    assert await replay_dead_letters(fake, producer, idle_polls=2) == 2
    topic, _, _, headers = producer.sent[0]
    assert topic == RETRY_TOPIC
    assert headers == {"id": "e1", "x-attempt": "1", "x-original-topic": "ledger.events"}
    assert fake.commits == 2


def test_fake_producer_matches_the_aiokafka_signature() -> None:
    """The fake must take arguments where aiokafka does, or a wrong call passes the tests."""
    from aiokafka import AIOKafkaProducer

    real = list(inspect.signature(AIOKafkaProducer.send_and_wait).parameters)
    fake = list(inspect.signature(FakeProducer.send_and_wait).parameters)
    assert fake == real


def test_headers_without_a_value_read_as_empty() -> None:
    record = FakeRecord(headers=[("id", b"e1"), ("traceparent", None)])
    assert to_message(record).headers == {"id": "e1", "traceparent": ""}
