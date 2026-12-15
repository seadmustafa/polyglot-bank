"""Generate the Avro event schemas from one source of truth.

Every schema is self-contained (metadata and money types inlined) so any consumer can decode it
without schema references. Run: python contracts/avro/tools/generate.py
"""

import json
from pathlib import Path

NS = "io.github.seadmustafa.polyglotbank.events"
ROOT = Path(__file__).resolve().parent.parent

METADATA = {
    "type": "record",
    "name": "EventMetadata",
    "namespace": f"{NS}.common",
    "doc": "Envelope fields carried by every message.",
    "fields": [
        {"name": "messageId", "type": {"type": "string", "logicalType": "uuid"},
         "doc": "Unique per message; consumers dedupe on it (inbox pattern)."},
        {"name": "correlationId", "type": {"type": "string", "logicalType": "uuid"},
         "doc": "The transfer or customer id the message belongs to."},
        {"name": "causationId", "type": ["null", {"type": "string", "logicalType": "uuid"}],
         "default": None, "doc": "messageId of the message that caused this one."},
        {"name": "occurredAt", "type": {"type": "long", "logicalType": "timestamp-micros"}},
        {"name": "producer", "type": "string", "doc": "Service that wrote the message."},
    ],
}

MONEY = {
    "type": "record",
    "name": "Money",
    "namespace": f"{NS}.common",
    "fields": [
        {"name": "amount",
         "type": {"type": "bytes", "logicalType": "decimal", "precision": 19, "scale": 4}},
        {"name": "currency", "type": {"type": "enum", "name": "Currency",
                                      "namespace": f"{NS}.common", "symbols": ["TRY", "EUR"]}},
    ],
}


def uuid(name: str, doc: str = "") -> dict:
    field = {"name": name, "type": {"type": "string", "logicalType": "uuid"}}
    if doc:
        field["doc"] = doc
    return field


def schema(folder: str, name: str, doc: str, fields: list) -> None:
    body = [{"name": "metadata", "type": METADATA}]
    money_used = False
    for f in fields:
        if f.get("type") == "MONEY":
            f = {**f, "type": f"{NS}.common.Money" if money_used else MONEY}
            money_used = True
        body.append(f)
    record = {
        "type": "record",
        "name": name,
        "namespace": f"{NS}.{folder.replace('/', '.')}",
        "doc": doc,
        "fields": body,
    }
    path = ROOT / folder / f"{name}.avsc"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(record, indent=2) + "\n")


IBAN = {"name": "iban", "type": "string"}

# customer.events
schema("customer", "CustomerRegistered", "A customer signed up.", [uuid("customerId")])
schema("customer", "KycApproved", "Identity verified; accounts may be opened.", [uuid("customerId")])
schema("customer", "KycRejected", "Identity not verified.", [
    uuid("customerId"),
    {"name": "reason", "type": {"type": "enum", "name": "RejectionReason", "symbols": [
        "DOCUMENT_UNREADABLE", "DOCUMENT_EXPIRED", "SELFIE_MISMATCH", "SANCTIONS_HIT", "UNDERAGE"]}},
])

# ledger.commands (sent by the payment saga)
schema("ledger/commands", "ReserveFunds", "Place a hold on the source account.", [
    uuid("commandId", "Stable across retries; the ledger dedupes on it."),
    uuid("transferId"), uuid("sourceAccountId"), {"name": "amount", "type": "MONEY"},
])
schema("ledger/commands", "CommitReservation", "Settle a hold: debit source, credit destination.", [
    uuid("commandId", "Stable across retries; the ledger dedupes on it."),
    uuid("transferId"), uuid("sourceAccountId"), {"name": "destinationIban", "type": "string"},
])
schema("ledger/commands", "ReleaseReservation", "Compensation: release a hold without moving money.", [
    uuid("commandId", "Stable across retries; the ledger dedupes on it."),
    uuid("transferId"), uuid("sourceAccountId"),
])

# ledger.events
schema("ledger/events", "AccountOpened", "A current account was opened.", [
    uuid("accountId"), uuid("customerId"), IBAN,
    {"name": "currency", "type": {"type": "enum", "name": "AccountCurrency", "symbols": ["TRY", "EUR"]}},
])
schema("ledger/events", "FundsDeposited", "Funds were added from external cash.", [
    uuid("accountId"), {"name": "amount", "type": "MONEY"},
])
schema("ledger/events", "FundsReserved", "A hold was placed.", [
    uuid("transferId"), uuid("sourceAccountId"), {"name": "amount", "type": "MONEY"},
])
schema("ledger/events", "FundsReservationRejected", "A hold could not be placed.", [
    uuid("transferId"), uuid("sourceAccountId"),
    {"name": "reason", "type": {"type": "enum", "name": "ReservationRejectionReason", "symbols": [
        "INSUFFICIENT_FUNDS", "LIMIT_EXCEEDED", "ACCOUNT_FROZEN", "ACCOUNT_CLOSED"]}},
])
schema("ledger/events", "ReservationCommitted", "Money moved; postings sum to zero.", [
    uuid("transferId"), uuid("sourceAccountId"), uuid("destinationAccountId"),
    uuid("journalEntryId"), {"name": "amount", "type": "MONEY"},
])
schema("ledger/events", "ReservationCommitRejected", "Settlement refused; the saga must compensate.", [
    uuid("transferId"),
    {"name": "reason", "type": {"type": "enum", "name": "CommitRejectionReason", "symbols": [
        "DESTINATION_NOT_FOUND", "DESTINATION_FROZEN", "DESTINATION_CLOSED", "CURRENCY_MISMATCH"]}},
])
schema("ledger/events", "ReservationReleased", "A hold was released (compensation done).", [
    uuid("transferId"), uuid("sourceAccountId"),
])

# payment.events
schema("payment", "TransferInitiated", "A transfer was accepted.", [
    uuid("transferId"), uuid("customerId"), uuid("sourceAccountId"),
    {"name": "destinationIban", "type": "string"}, {"name": "amount", "type": "MONEY"},
])
schema("payment", "TransferHeldForReview", "Fraud scoring asked for a person to decide.", [
    uuid("transferId"), {"name": "score", "type": "double"},
    {"name": "reasonCodes", "type": {"type": "array", "items": "string"}},
])
schema("payment", "TransferCompleted", "Money arrived.", [
    uuid("transferId"), uuid("sourceAccountId"), uuid("destinationAccountId"),
    {"name": "amount", "type": "MONEY"},
])
schema("payment", "TransferFailed", "The transfer ended without moving money.", [
    uuid("transferId"),
    {"name": "state", "type": {"type": "enum", "name": "TerminalState", "symbols": ["REJECTED", "FAILED"]}},
    {"name": "reason", "type": {"type": "enum", "name": "FailureReason", "symbols": [
        "INSUFFICIENT_FUNDS", "LIMIT_EXCEEDED", "ACCOUNT_FROZEN", "DESTINATION_UNAVAILABLE",
        "FRAUD_DECLINED", "REVIEW_REJECTED"]}},
])

# fraud.decisions
schema("fraud", "FraudDecisionRecorded", "Audit record of every scoring decision.", [
    uuid("transferId"),
    {"name": "decision", "type": {"type": "enum", "name": "Decision", "symbols": ["APPROVE", "REVIEW", "DECLINE"]}},
    {"name": "score", "type": "double"},
    {"name": "reasonCodes", "type": {"type": "array", "items": "string"}},
    {"name": "modelVersion", "type": "string"},
    {"name": "rulesVersion", "type": "string"},
    {"name": "fallback", "type": "boolean", "default": False,
     "doc": "True when the payment service applied its fallback because the scorer was down."},
])
