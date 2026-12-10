"""Parse every Avro schema and fail on the first invalid one. Used in CI."""

import json
import sys
from pathlib import Path

from fastavro import parse_schema

ROOT = Path(__file__).resolve().parent.parent
files = sorted(p for p in ROOT.rglob("*.avsc"))
for path in files:
    try:
        parse_schema(json.loads(path.read_text()))
    except Exception as exc:  # noqa: BLE001 - report any parse failure with its file
        print(f"INVALID {path.relative_to(ROOT)}: {exc}")
        sys.exit(1)
print(f"{len(files)} Avro schemas valid")
