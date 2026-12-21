"""Runtime settings, read from environment variables."""

from pydantic import SecretStr
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Every setting the service reads at start-up."""

    model_config = SettingsConfigDict(env_prefix="", extra="ignore")

    service_name: str = "insights-service"
    service_version: str = "dev"
    # Loopback by default; the container image sets LISTEN_HOST=0.0.0.0 explicitly.
    listen_host: str = "127.0.0.1"
    listen_port: int = 8085

    # libpq connection string. The password comes from PGPASSWORD, never from this URL.
    # Empty means "no database": the HTTP API then answers 503 (used by unit tests).
    database_url: str = ""
    database_pool_max: int = 10

    # Kafka. Empty bootstrap means the projection consumers do not start.
    kafka_bootstrap: str = ""
    consumer_group: str = "insights-service"
    # SASL/PLAIN over TLS as this service's own Kafka user (ADR 19). An empty username means
    # plaintext without authentication; a username requires the password and the CA file.
    kafka_sasl_username: str = ""
    kafka_sasl_password: SecretStr = SecretStr("")
    kafka_ca_file: str = ""

    # customer-service resolves the caller's customer id from their token (ADR 0007).
    customer_service_url: str = "http://localhost:8081"
    customer_service_timeout_seconds: float = 3.0
