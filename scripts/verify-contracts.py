#!/usr/bin/env python3
"""Consumer-driven contract check for events.

Each consumer lists in contracts/consumers/<consumer>.json the event types it reads and the
fields it needs from them. This script checks events against every consumer's needs:

  verify-contracts.py --self-check
      every contract's own example satisfies its requirements (run in the docs job; the
      consumers' unit tests then prove that they parse those examples)

  verify-contracts.py EVENTS
      every event that producers actually published in the end-to-end run satisfies the needs
      of every consumer of its type. EVENTS has one event per line: topic, a tab, the Kafka
      headers as printed by kafka-console-consumer (eventType:<type>,...), a tab, the key, a
      tab, the JSON value. A contracted type that never appeared is reported as unverified
      (the journeys do not reach every path, such as a rejected KYC), not as a failure.

Field types: uuid, string, decimal, currency, iban, money (a decimal "amount" with a sibling
"currency", or an {"amount", "currency"} object). A trailing ? makes the field optional.
"""

from __future__ import annotations

import json
import re
import sys
import uuid
from pathlib import Path
from typing import Any

CONTRACTS = Path(__file__).resolve().parent.parent / "contracts" / "consumers"
DECIMAL = re.compile(r"^\d{1,15}(\.\d{1,4})?$")
CURRENCY = re.compile(r"^[A-Z]{3}$")
IBAN = re.compile(r"^[A-Z]{2}\d{2}[A-Z0-9]{11,30}$")


def lookup(value: Any, path: str) -> tuple[bool, Any]:
    for part in path.split("."):
        if not isinstance(value, dict) or part not in value:
            return False, None
        value = value[part]
    return True, value


def problems_with(field: str, kind: str, value: Any, payload: dict[str, Any]) -> str | None:
    if kind == "uuid":
        try:
            uuid.UUID(str(value))
        except ValueError:
            return f"{field} is not a UUID"
        return None if isinstance(value, str) else f"{field} is not a string"
    if kind == "string":
        return None if isinstance(value, str) else f"{field} is not a string"
    if kind == "decimal":
        return None if isinstance(value, str) and DECIMAL.match(value) else f"{field} is not a decimal string"
    if kind == "currency":
        return None if isinstance(value, str) and CURRENCY.match(value) else f"{field} is not a currency"
    if kind == "iban":
        return None if isinstance(value, str) and IBAN.match(value) else f"{field} is not an IBAN"
    if kind == "money":
        amount, currency = (value.get("amount"), value.get("currency")) if isinstance(value, dict) else (
            value, payload.get("currency"))
        if not (isinstance(amount, str) and DECIMAL.match(amount)):
            return f"{field} has no decimal amount"
        if not (isinstance(currency, str) and CURRENCY.match(currency)):
            return f"{field} has no currency"
        return None
    return f"{field} has unknown contract type {kind}"


def check(message: dict[str, Any], payload: Any, key: str | None) -> list[str]:
    if not isinstance(payload, dict):
        return ["payload is not a JSON object"]
    found = []
    for field, kind in message["requires"].items():
        optional = kind.endswith("?")
        kind = kind.rstrip("?")
        present, value = lookup(payload, field)
        if not present or value is None:
            if not optional:
                found.append(f"{field} is missing")
            continue
        problem = problems_with(field, kind, value, payload)
        if problem:
            found.append(problem)
    if key is not None and message.get("key") == "uuid":
        try:
            uuid.UUID(key)
        except ValueError:
            found.append(f"the Kafka key {key!r} is not a UUID")
    return found


def contracts() -> list[tuple[str, dict[str, Any]]]:
    out = []
    for path in sorted(CONTRACTS.glob("*.json")):
        doc = json.loads(path.read_text(encoding="utf-8"))
        out.extend((doc["consumer"], m) for m in doc["messages"])
    return out


def self_check() -> int:
    failures = 0
    for consumer, message in contracts():
        for problem in check(message, message["example"], None):
            print(f"{consumer} {message['eventType']} example: {problem}")
            failures += 1
    print(f"{len(contracts())} contracted messages, {failures} problem(s) in their examples")
    return 1 if failures else 0


def event_type(headers: str) -> str | None:
    for pair in headers.split(","):
        name, _, value = pair.partition(":")
        if name.strip() == "eventType":
            return value.strip().strip('"')
    return None


def verify(events_file: str) -> int:
    expected = contracts()
    seen: dict[tuple[str, str], int] = {}
    failures = 0
    for line_number, line in enumerate(Path(events_file).read_text(encoding="utf-8").splitlines(), 1):
        parts = line.split("\t", 3)
        if len(parts) != 4:
            continue
        topic, headers, key, value = parts
        kind = event_type(headers)
        for consumer, message in expected:
            if message["topic"] != topic or message["eventType"] != kind:
                continue
            seen[(consumer, kind)] = seen.get((consumer, kind), 0) + 1
            try:
                payload = json.loads(value)
            except json.JSONDecodeError:
                payload = None
            for problem in check(message, payload, key):
                print(f"line {line_number}: {topic} {kind} breaks {consumer}'s contract: {problem}")
                failures += 1
    for consumer, message in expected:
        count = seen.get((consumer, message["eventType"]), 0)
        print(f"{consumer} <- {message['topic']} {message['eventType']}: {count} event(s) checked")
        if count == 0:
            print(f"  warning: none published, so this contract was not checked against a producer")
    return 1 if failures else 0


def main() -> int:
    if sys.argv[1:] == ["--self-check"]:
        return self_check()
    if len(sys.argv) == 2:
        return verify(sys.argv[1])
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main())
