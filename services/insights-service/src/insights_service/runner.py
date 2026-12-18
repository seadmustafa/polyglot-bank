"""Wires the projection consumers and the dead-letter replay to Kafka (aiokafka)."""

import asyncio
import contextlib
import logging
from collections.abc import Awaitable, Callable
from typing import Any

from aiokafka import AIOKafkaConsumer, AIOKafkaProducer
from aiokafka.helpers import create_ssl_context

from insights_service.broker import (
    DLQ_TOPIC,
    RETRY_TOPIC,
    TOPIC,
    Handler,
    ProjectionConsumer,
    replay_dead_letters,
)
from insights_service.settings import Settings

log = logging.getLogger(__name__)

RESTART_DELAY_SECONDS = 5.0


def security(settings: Settings) -> dict[str, Any]:
    """Client arguments for TLS and SASL/PLAIN, or none for a plaintext broker (ADR 19)."""
    username = settings.kafka_sasl_username
    password = settings.kafka_sasl_password.get_secret_value()
    if not username:
        if password or settings.kafka_ca_file:
            raise ValueError("KAFKA_SASL_USERNAME is required with a password or CA")
        return {}
    if not password or not settings.kafka_ca_file:
        # A password must never travel over plaintext.
        raise ValueError("SASL needs KAFKA_SASL_PASSWORD and KAFKA_CA_FILE (TLS)")
    return {
        "security_protocol": "SASL_SSL",
        "sasl_mechanism": "PLAIN",
        "sasl_plain_username": username,
        "sasl_plain_password": password,
        "ssl_context": create_ssl_context(cafile=settings.kafka_ca_file),
    }


def _consumer(settings: Settings, group: str, topic: str) -> AIOKafkaConsumer:
    return AIOKafkaConsumer(
        topic,
        bootstrap_servers=settings.kafka_bootstrap,
        **security(settings),
        group_id=group,
        enable_auto_commit=False,
        # A new group starts from the oldest event retained, so the read model can be rebuilt.
        auto_offset_reset="earliest",
        metadata_max_age_ms=30_000,
        client_id=settings.service_name,
    )


async def _supervise(
    settings: Settings, handler: Handler, group: str, topic: str, stop: asyncio.Event
) -> None:
    """Run one consumer group and restart it after a failure, until stop is set."""
    while not stop.is_set():
        consumer = _consumer(settings, group, topic)
        producer = AIOKafkaProducer(
            bootstrap_servers=settings.kafka_bootstrap,
            acks="all",
            enable_idempotence=True,
            **security(settings),
        )
        try:
            await consumer.start()
            await producer.start()
            log.info("consumer started", extra={"group": group, "topic": topic})
            await ProjectionConsumer(consumer, producer, handler, group=group).run(stop)
        except asyncio.CancelledError:
            raise
        except Exception:
            log.exception("consumer stopped; restarting", extra={"group": group})
            with contextlib.suppress(TimeoutError):
                await asyncio.wait_for(stop.wait(), RESTART_DELAY_SECONDS)
        finally:
            await consumer.stop()
            await producer.stop()


async def start_consumers(settings: Settings, handler: Handler) -> Callable[[], Awaitable[None]]:
    """Start the main and the retry consumer group; return a function that stops both."""
    stop = asyncio.Event()
    tasks: list[asyncio.Task[None]] = []
    if settings.kafka_bootstrap:
        group = settings.consumer_group
        tasks = [
            asyncio.create_task(_supervise(settings, handler, group, TOPIC, stop)),
            asyncio.create_task(_supervise(settings, handler, f"{group}-retry", RETRY_TOPIC, stop)),
        ]
    else:
        log.warning("KAFKA_BOOTSTRAP is not set; projections are not consumed")

    async def stop_all() -> None:
        stop.set()
        if tasks:
            _, pending = await asyncio.wait(tasks, timeout=10)
            for task in pending:
                task.cancel()

    return stop_all


async def replay(settings: Settings) -> int:
    """Send every dead letter of ledger.events to its retry topic once."""
    consumer = _consumer(settings, f"{settings.consumer_group}-dlq-replay", DLQ_TOPIC)
    producer = AIOKafkaProducer(
        bootstrap_servers=settings.kafka_bootstrap, acks="all", **security(settings)
    )
    await consumer.start()
    await producer.start()
    try:
        return await replay_dead_letters(consumer, producer)
    finally:
        await consumer.stop()
        await producer.stop()
