#!/usr/bin/env python3
"""Register every event and command Avro schema using its record fullname as the subject."""

import http.client
import json
import os
from pathlib import Path
from urllib.parse import SplitResult, quote, urlsplit


def registry_url_parts(registry: str) -> tuple[SplitResult, int | None]:
    try:
        parsed = urlsplit(registry)
        port = parsed.port
    except ValueError as error:
        raise ValueError("SCHEMA_REGISTRY_URL must be a valid absolute HTTP(S) URL") from error

    if (
        parsed.scheme not in {"http", "https"}
        or not parsed.hostname
        or parsed.username is not None
        or parsed.password is not None
        or parsed.query
        or parsed.fragment
    ):
        raise ValueError("SCHEMA_REGISTRY_URL must be a valid absolute HTTP(S) URL")

    return parsed, port


def main() -> None:
    registry = os.environ.get("SCHEMA_REGISTRY_URL", "http://schema-registry:8081").rstrip("/")
    parsed_registry, registry_port = registry_url_parts(registry)
    schemas = sorted(Path("/schemas").rglob("*.avsc"))
    if not schemas:
        raise RuntimeError("no Avro schemas were mounted")

    for path in schemas:
        schema = json.loads(path.read_text(encoding="utf-8"))
        subject = f"{schema['namespace']}.{schema['name']}"
        payload = json.dumps(
            {"schemaType": "AVRO", "schema": json.dumps(schema, separators=(",", ":"))}
        ).encode()
        endpoint = (
            f"{parsed_registry.path.rstrip('/')}/subjects/"
            f"{quote(subject, safe='')}/versions"
        )
        connection_class = (
            http.client.HTTPSConnection
            if parsed_registry.scheme == "https"
            else http.client.HTTPConnection
        )
        connection = connection_class(parsed_registry.hostname, registry_port, timeout=10)
        # http.client connections are not context managers; close explicitly.
        try:
            connection.request(
                "POST",
                endpoint,
                body=payload,
                headers={"Content-Type": "application/vnd.schemaregistry.v1+json"},
            )
            response = connection.getresponse()
            body = response.read()
            if not 200 <= response.status < 300:
                raise RuntimeError(
                    f"schema registry returned HTTP {response.status} for {subject}: {body[:300]!r}"
                )
        except (http.client.HTTPException, OSError, TimeoutError) as error:
            raise RuntimeError(f"could not register Avro schema subject {subject}") from error
        finally:
            connection.close()
        print(f"registered {subject}")


if __name__ == "__main__":
    main()
