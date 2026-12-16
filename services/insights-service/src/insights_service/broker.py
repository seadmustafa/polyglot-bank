"""Kafka consumers for the projection, with retry and dead-letter topics.

The same pattern as the Go notification service (docs/operations.md): a failed event is not
retried in place, which would block its partition. It is copied to ``<topic>.retry`` with an
attempt counter and a not-before time, and the main consumer moves on. A second consumer group
works through the retry topic after the back-off. After :data:`MAX_ATTEMPTS`, or at once for a
:class:`PermanentError`, the event goes to ``<topic>.dlq``. The read side is the only consumer
of ``ledger.events.retry``, so nothing else sees these copies.

Dead letters are replayed into the retry topic, not back into ``ledger.events``: other
consumers may subscribe to ``ledger.events`` later, and a replay is meant for the read side only.
"""

import asyncio
import logging
from collections.abc import Awaitable, Callable, Mapping, Sequence
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from typing import Protocol

from insights_service import telemetry
from insights_service.events import (
    HEADER_ATTEMPT,
    HEADER_ERROR,
    HEADER_NOT_BEFORE,
    HEADER_ORIGINAL_TOPIC,
    Message,
    PermanentError,
)

MAX_ATTEMPTS = 4
"""Counts the first try: an event is tried this often before it is dead-lettered."""

TOPIC = "ledger.events"
RETRY_TOPIC = f"{TOPIC}.retry"
DLQ_TOPIC = f"{TOPIC}.dlq"

log = logging.getLogger(__name__)


class Record(Protocol):
    """The fields of an aiokafka ConsumerRecord that the consumer reads."""

    @property
    def topic(self) -> str: ...
    @property
    def partition(self) -> int: ...
    @property
    def offset(self) -> int: ...
    @property
    def timestamp(self) -> int: ...
    @property
    def key(self) -> bytes | None: ...
    @property
    def value(self) -> bytes | None: ...
    @property
    def headers(self) -> Sequence[tuple[str, bytes | None]]: ...


class Producer(Protocol):
    """The part of aiokafka's producer used here, with its parameters in the same order."""

    async def send_and_wait(
        self,
        topic: str,
        value: bytes | None = None,
        key: bytes | None = None,
        partition: int | None = None,
        timestamp_ms: int | None = None,
        headers: list[tuple[str, bytes]] | None = None,
    ) -> object: ...


class Consumer(Protocol):
    async def getmany(self, *, timeout_ms: int) -> Mapping[object, Sequence[Record]]: ...
    async def commit(self) -> None: ...


Handler = Callable[[Message], Awaitable[None]]


def default_backoff(attempt: int) -> timedelta:
    """2 s, 10 s and 50 s before the three retries (attempt 2 is the first retry)."""
    return timedelta(seconds=2 * 5 ** max(attempt - 2, 0))


def to_message(record: Record) -> Message:
    # Debezium writes a header with no value when an outbox row has no traceparent.
    headers = {
        name: (value or b"").decode("utf-8", "replace") for name, value in record.headers or ()
    }
    key = (record.key or b"").decode("utf-8", "replace").strip('"')
    return Message(
        topic=record.topic,
        partition=record.partition,
        offset=record.offset,
        key=key,
        value=record.value or b"",
        headers=headers,
        timestamp_ms=record.timestamp,
    )


def retry_headers(
    original: Sequence[tuple[str, bytes | None]], extra: Mapping[str, str]
) -> list[tuple[str, bytes]]:
    """The original headers without retry metadata, plus extra."""
    kept = [(name, value or b"") for name, value in original or () if not name.startswith("x-")]
    return kept + [(name, value.encode()) for name, value in extra.items()]


@dataclass
class ProjectionConsumer:
    """Applies records from one consumer group and routes failures."""

    consumer: Consumer
    producer: Producer
    handler: Handler
    now: Callable[[], datetime] = field(default=lambda: datetime.now(UTC))
    backoff: Callable[[int], timedelta] = default_backoff
    sleep: Callable[[float], Awaitable[None]] = asyncio.sleep
    group: str = "unknown"

    async def run_once(self, timeout_ms: int = 1000) -> int:
        """Process one poll and commit it; return how many records it held.

        Offsets are committed only after every record has been applied or handed to a retry
        or dead-letter topic, so nothing is lost on a crash.
        """
        batches = await self.consumer.getmany(timeout_ms=timeout_ms)
        count = 0
        for records in batches.values():
            for record in records:
                await self.process(record)
                count += 1
        if count:
            await self.consumer.commit()
        return count

    async def run(self, stop: asyncio.Event) -> None:
        while not stop.is_set():
            await self.run_once()

    async def process(self, record: Record) -> None:
        message = to_message(record)
        not_before = message.header(HEADER_NOT_BEFORE)
        if not_before:
            try:
                wait = (datetime.fromisoformat(not_before) - self.now()).total_seconds()
            except ValueError:
                wait = 0
            if wait > 0:
                await self.sleep(wait)
        # The ledger's trace context rides in the traceparent header the outbox relay writes,
        # and survives retries and dead letters, so a late projection is still in its trace.
        with telemetry.consume(
            message.source_topic,
            self.group,
            message.headers,
            {
                "messaging.destination.name": message.topic,
                "messaging.destination.partition.id": str(message.partition),
                "messaging.kafka.offset": message.offset,
                "messaging.message.id": message.event_id,
                "pb.event.type": message.event_type,
                "pb.event.attempt": message.attempt,
            },
        ) as span:
            try:
                await self.handler(message)
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # every failure is routed; none may stop the partition
                target = await self._route_failure(record, message, exc)
                telemetry.mark_failed(span, exc, target)

    async def _route_failure(self, record: Record, message: Message, exc: Exception) -> str:
        attempt = message.attempt + 1
        target = RETRY_TOPIC
        if isinstance(exc, PermanentError) or attempt > MAX_ATTEMPTS:
            target = DLQ_TOPIC
        log.warning(
            "event failed",
            extra={
                "eventId": message.event_id,
                "eventType": message.event_type,
                "attempt": message.attempt,
                "to": target,
                "error": str(exc)[:500],
            },
        )
        headers = retry_headers(
            record.headers,
            {
                HEADER_ATTEMPT: str(attempt),
                HEADER_ORIGINAL_TOPIC: message.source_topic,
                HEADER_NOT_BEFORE: (self.now() + self.backoff(attempt)).isoformat(),
                HEADER_ERROR: f"{type(exc).__name__}: {exc}"[:500],
            },
        )
        await self.producer.send_and_wait(
            target, value=record.value, key=record.key, headers=headers
        )
        return target


async def replay_dead_letters(
    consumer: Consumer, producer: Producer, idle_polls: int = 3, timeout_ms: int = 2000
) -> int:
    """Copy dead letters to the retry topic as first retries; return how many were replayed.

    Stops after idle_polls polls in a row bring nothing. The projector's inbox makes a
    replay of an event that was already applied harmless.
    """
    replayed, idle = 0, 0
    while idle < idle_polls:
        batches = await consumer.getmany(timeout_ms=timeout_ms)
        records = [record for batch in batches.values() for record in batch]
        if not records:
            idle += 1
            continue
        idle = 0
        for record in records:
            headers = retry_headers(
                record.headers, {HEADER_ATTEMPT: "1", HEADER_ORIGINAL_TOPIC: TOPIC}
            )
            await producer.send_and_wait(
                RETRY_TOPIC, value=record.value, key=record.key, headers=headers
            )
        await consumer.commit()
        replayed += len(records)
    return replayed
