"""Runtime settings, read from environment variables."""

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Every setting the service reads at start-up."""

    model_config = SettingsConfigDict(env_prefix="", extra="ignore")

    service_name: str = "insights-service"
    service_version: str = "dev"
    # Loopback by default; the container image sets LISTEN_HOST=0.0.0.0 explicitly.
    listen_host: str = "127.0.0.1"
    listen_port: int = 8085
