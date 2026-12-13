#!/usr/bin/env python3
"""Register every event and command Avro schema using its record fullname as the subject."""

import json
import os
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


def main() -> None:
    registry = os.environ.get("SCHEMA_REGISTRY_URL", "http://schema-registry:8081").rstrip("/")
    schemas = sorted(Path("/schemas").rglob("*.avsc"))
    if not schemas:
        raise RuntimeError("no Avro schemas were mounted")

    for path in schemas:
        schema = json.loads(path.read_text(encoding="utf-8"))
        subject = f"{schema['namespace']}.{schema['name']}"
        payload = json.dumps(
            {"schemaType": "AVRO", "schema": json.dumps(schema, separators=(",", ":"))}
        ).encode()
        request = Request(
            f"{registry}/subjects/{subject}/versions",
            data=payload,
            headers={"Content-Type": "application/vnd.schemaregistry.v1+json"},
            method="POST",
        )
        try:
            with urlopen(request, timeout=10) as response:
                response.read()
        except (HTTPError, URLError, TimeoutError) as error:
            raise RuntimeError(f"could not register Avro schema subject {subject}") from error
        print(f"registered {subject}")


if __name__ == "__main__":
    main()
