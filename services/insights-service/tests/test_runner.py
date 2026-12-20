import asyncio
from pathlib import Path
from typing import Any

import pytest
from conftest import TEST_DSN
from pydantic import SecretStr

from insights_service import runner
from insights_service.events import Message
from insights_service.main import run, start_platform
from insights_service.read_model import ReadModel
from insights_service.settings import Settings

pytestmark = pytest.mark.anyio


class FakeKafka:
    """Stands in for AIOKafkaConsumer and AIOKafkaProducer."""

    instances: list["FakeKafka"] = []  # noqa: RUF012 - shared test record
    fail_start = False

    def __init__(self, *topics: str, **config: Any) -> None:
        self.topics = topics
        self.config = config
        self.started = self.stopped = False
        self.polls = 0
        FakeKafka.instances.append(self)

    async def start(self) -> None:
        if FakeKafka.fail_start:
            FakeKafka.fail_start = False
            raise ConnectionError("broker down")
        self.started = True

    async def stop(self) -> None:
        self.stopped = True

    async def getmany(self, *, timeout_ms: int) -> dict[object, list[object]]:
        self.polls += 1
        await asyncio.sleep(0.01)
        return {}

    async def commit(self) -> None:
        return None

    async def send_and_wait(self, *args: object, **kwargs: object) -> None:
        return None


@pytest.fixture(autouse=True)
def fake_kafka(monkeypatch: pytest.MonkeyPatch) -> None:
    FakeKafka.instances = []
    monkeypatch.setattr(runner, "AIOKafkaConsumer", FakeKafka)
    monkeypatch.setattr(runner, "AIOKafkaProducer", FakeKafka)
    monkeypatch.setattr(runner, "RESTART_DELAY_SECONDS", 0.01)


async def handler(_message: Message) -> None:
    return None


async def test_consumers_need_a_bootstrap_server() -> None:
    stop = await runner.start_consumers(Settings(kafka_bootstrap=""), handler)
    await stop()
    assert FakeKafka.instances == []


async def test_main_and_retry_groups_start_and_stop() -> None:
    FakeKafka.fail_start = True  # the first consumer restarts once
    stop = await runner.start_consumers(Settings(kafka_bootstrap="kafka:9092"), handler)
    await asyncio.sleep(0.1)
    await stop()
    consumers = [k for k in FakeKafka.instances if k.topics]
    assert {k.topics[0] for k in consumers} == {"ledger.events", "ledger.events.retry"}
    groups = {k.config["group_id"] for k in consumers}
    assert groups == {"insights-service", "insights-service-retry"}
    assert all(k.config["enable_auto_commit"] is False for k in consumers)
    assert all(k.stopped for k in FakeKafka.instances)


async def test_replay_reads_the_dead_letter_topic() -> None:
    assert await runner.replay(Settings(kafka_bootstrap="kafka:9092")) == 0
    consumer = next(k for k in FakeKafka.instances if k.topics)
    assert consumer.topics == ("ledger.events.dlq",)
    assert consumer.config["group_id"] == "insights-service-dlq-replay"


def test_replay_command(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr("sys.argv", ["insights-service", "replay-dlq"])
    monkeypatch.setenv("KAFKA_BOOTSTRAP", "kafka:9092")
    monkeypatch.setattr(runner, "replay_dead_letters", _no_dead_letters)
    run()


async def _no_dead_letters(*_args: object, **_kwargs: object) -> int:
    return 0


async def test_platform_starts_with_a_database() -> None:
    if not TEST_DSN:
        pytest.skip("INSIGHTS_TEST_DSN is not set")
    reads, stop = await start_platform(Settings(database_url=TEST_DSN, kafka_bootstrap=""))
    assert isinstance(reads, ReadModel)
    await stop()


# A CA certificate (public, no key) so that create_ssl_context has something real to load.
CA_FILE = str(Path(__file__).parent / "fixtures" / "test-ca.crt")
PASSWORD = SecretStr("test-only-password")


def test_security_is_sasl_over_tls_or_nothing() -> None:
    assert runner.security(Settings()) == {}
    ca = CA_FILE
    secured = runner.security(
        Settings(
            kafka_sasl_username="insights-service", kafka_sasl_password=PASSWORD, kafka_ca_file=ca
        )
    )
    assert secured["security_protocol"] == "SASL_SSL"
    assert secured["sasl_mechanism"] == "PLAIN"
    assert secured["sasl_plain_username"] == "insights-service"
    assert secured["sasl_plain_password"] == PASSWORD.get_secret_value()
    assert secured["ssl_context"].verify_mode.name == "CERT_REQUIRED"
    assert secured["ssl_context"].check_hostname is True
    half_configured = (
        Settings(kafka_sasl_password=PASSWORD, kafka_ca_file=ca),  # no user
        Settings(kafka_sasl_username="u", kafka_sasl_password=PASSWORD),  # no TLS
        Settings(kafka_sasl_username="u", kafka_ca_file=ca),  # no password
    )
    for settings in half_configured:
        with pytest.raises(ValueError, match="KAFKA_"):
            runner.security(settings)


async def test_consumers_and_producers_sign_in() -> None:
    settings = Settings(
        kafka_bootstrap="kafka:9092",
        kafka_sasl_username="insights-service",
        kafka_sasl_password=PASSWORD,
        kafka_ca_file=CA_FILE,
    )
    stop = await runner.start_consumers(settings, handler)
    for _ in range(100):
        if len(FakeKafka.instances) >= 4:
            break
        await asyncio.sleep(0.01)
    await stop()
    assert len(FakeKafka.instances) >= 4  # a consumer and a producer per group
    for client in FakeKafka.instances:
        assert client.config["security_protocol"] == "SASL_SSL"
        assert client.config["sasl_plain_username"] == "insights-service"
