"""Renders every README diagram of Polyglot Bank, in a light and a dark variant.

    python3 docs/diagrams/src/diagrams.py          # write docs/diagrams/*.svg
    python3 docs/diagrams/src/diagrams.py --check  # fail if a committed SVG is stale

Only the Python standard library is used. Each diagram is drawn at 880 px wide, which is the
width GitHub gives README images, so a 12 px font here is 12 px on screen.
"""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Callable

from svgkit import ACCENT, DARK, LANG, LIGHT, Canvas, Theme, legend, readable, text_width

OUT = Path(__file__).resolve().parent.parent
W = 880

PLANNED = "#94A3B8"  # neutral colour for arrows that do not exist yet


def planned_color(t: Theme) -> str:
    return "#64748B" if t.name == "light" else "#8B98AB"


# ------------------------------------------------------------------------------------------------
# Hero banner
# ------------------------------------------------------------------------------------------------
def hero(t: Theme) -> Canvas:
    c = Canvas(W, 210, t, "Polyglot Bank",
               "A digital bank built as a reference for polyglot microservices: Go, Rust, Java, "
               "Kotlin, Python and TypeScript services with sagas, outbox and CQRS.")
    c.rect(0, 0, W, 210, r=18, fill=ACCENT["client"], opacity=t.tint * 0.9)
    c.text(36, 64, "Polyglot Bank", 34, t.text, 800)
    c.text(36, 94, "A small digital bank, built the way large systems are built.", 16, t.muted, 500)
    c.text(36, 118, "Six languages · one platform · contracts first · tested and scanned on every commit",
           13, t.muted)
    chips = [("go", "Go", "Go"), ("rust", "Rust", "Rust"), ("openjdk", "Java", "Java"),
             ("kotlin", "Kotlin", "Kotlin"), ("python", "Python", "Python"),
             ("typescript", "TypeScript", "TypeScript")]
    x = 36
    for icon, label, lang in chips:
        color = LANG[lang]
        w = 40 + text_width(label, 13, True)
        c.rect(x, 146, w, 34, r=17, fill=t.card, stroke=color, sw=1.2, shadow=True)
        c.icon(icon, x + 10, 154, 18, color)
        c.text(x + 34, 168, label, 13, t.text, 700)
        x += w + 10
    return c


# ------------------------------------------------------------------------------------------------
# 1. Architecture and service communication
# ------------------------------------------------------------------------------------------------
def architecture(t: Theme) -> Canvas:
    c = Canvas(W, 1022, t, "Polyglot Bank architecture",
               "Browser to nginx web app to the Go edge gateway, which signs users in with Keycloak "
               "and keeps encrypted sessions in Valkey, then calls the Kotlin customer service, the "
               "Java ledger service and the Java payment service over REST with the user's token. "
               "The payment service runs the transfer saga: fraud scoring over gRPC in the Rust fraud "
               "service, then holds and settlement in the ledger under its own service identity. "
               "Each service owns a PostgreSQL database and writes events to an outbox table that "
               "Debezium relays to Kafka. The Go notification service consumes customer and payment "
               "events and sends e-mails and in-app notifications. The Python insights service projects "
               "ledger events into its own database and serves history and statements.")
    pc = planned_color(t)
    c.heading(20, 36, "Architecture and service communication",
              "What runs today, and what the next phases add (dashed cards)")

    # Client
    c.zone(20, 72, 840, 96, "Client", ACCENT["client"])
    c.card(290, 100, 300, 56, "web-app", "TypeScript · React 19 · nginx", icon="react",
           accent=LANG["TypeScript"])
    c.glyph("browser", 250, 114, 22, t.muted)
    c.text(236, 150, "browser", 12, t.muted, 500, "middle")

    # Edge and security
    c.zone(20, 184, 540, 160, "Edge", ACCENT["edge"])
    c.card(40, 212, 500, 116, "edge-gateway", "Go · net/http · backend for frontend", icon="go",
           accent=LANG["Go"],
           lines=("OIDC code flow + PKCE · CSRF header · rate limits",
                  "relays the user's token to services; browser never sees it"),
           store="Valkey: AES-256-GCM encrypted sessions")
    c.zone(572, 184, 288, 160, "Platform / Security", ACCENT["security"])
    c.card(588, 212, 256, 56, "Keycloak 26", "OpenID Connect provider", icon="keycloak",
           accent=ACCENT["security"])
    c.card(588, 276, 256, 56, "Vault", "Transit: customer PII encryption", icon="vault",
           accent=ACCENT["security"])

    # Core services
    c.zone(20, 360, 840, 282, "Core services", ACCENT["core"])
    cw, gap, x0 = 241, 44, 34
    cols = [x0, x0 + cw + gap, x0 + 2 * (cw + gap)]
    r1, r2, ch = 388, 528, 100
    c.card(cols[0], r1, cw, ch, "customer-service", "Kotlin · Spring Boot 4.2", icon="kotlin",
           accent=LANG["Kotlin"], lines=("profile, KYC (stub verifier)",), store="customer_db + outbox")
    c.card(cols[1], r1, cw, ch, "ledger-service", "Java 25 · Spring Boot 4.2", icon="openjdk",
           accent=LANG["Java"], lines=("accounts, journal, holds",), store="ledger_db + outbox")
    c.card(cols[2], r1, cw, ch, "payment-service", "Java 25 · Spring Boot 4.2", icon="openjdk",
           accent=LANG["Java"], lines=("saga · recovery · reviews",), store="payment_db + outbox")
    c.card(cols[0], r2, cw, ch, "insights-service", "Python 3.13 · FastAPI", icon="python",
           accent=LANG["Python"], lines=("CQRS read side: history, statements",),
           store="insights_db + inbox")
    c.card(cols[1], r2, cw, ch, "notification-service", "Go · net/http", icon="go",
           accent=LANG["Go"], lines=("e-mail + in-app, retry/DLQ",), store="notification_db + inbox")
    c.card(cols[2], r2, cw, ch, "fraud-service", "Rust · axum · tokio", icon="rust",
           accent=LANG["Rust"], lines=("rules + ONNX model (tract)", "gRPC on :9090"))

    # Messaging
    c.zone(20, 658, 840, 160, "Messaging", ACCENT["messaging"])
    c.card(34, 686, 526, 118, "Apache Kafka 4.4 (KRaft)", "topics, each with .retry and .dlq",
           icon="apachekafka", accent=ACCENT["messaging"],
           lines=("customer.events · ledger.commands · ledger.events",
                  "payment.events · fraud.decisions", ))
    c.card(604, 686, 241, 56, "Debezium Connect", "outbox relay (CDC)", glyph="bolt",
           accent=ACCENT["messaging"])
    c.card(604, 748, 241, 56, "Schema Registry", "17 Avro schemas", glyph="stack",
           accent=ACCENT["messaging"])

    # Data and observability
    c.zone(20, 834, 412, 108, "Data", ACCENT["data"])
    c.card(34, 862, 186, 66, "PostgreSQL 18", "one DB per service", icon="postgresql",
           accent=ACCENT["data"])
    c.card(232, 862, 186, 66, "Valkey 9.2", "gateway sessions", glyph="db",
           accent=ACCENT["data"])
    c.zone(448, 834, 412, 108, "Observability", ACCENT["observability"])
    c.card(462, 862, 384, 66, "Grafana LGTM + OpenTelemetry collector",
           "traces from every service, SLO dashboards", icon="grafana", accent=ACCENT["observability"])

    # CI/CD strip
    c.zone(20, 958, 840, 50, "CI/CD", ACCENT["cicd"])
    x = 92
    steps = ["GitHub Actions", "build + test", "SonarQube · CodeQL · Semgrep · Trivy",
             "GHCR + SBOM + cosign"]
    for i, s in enumerate(steps):
        w = c.pill(x, 990, s, ACCENT["cicd"], 12)
        if i < len(steps) - 1:
            c.arrow([(x + w + 4, 985), (x + w + 24, 985)], ACCENT["cicd"], width=1.4)
        x += w + 30

    # Arrows (drawn last so they sit on top of zones)
    c.arrow([(440, 156), (440, 212)], ACCENT["edge"], label="HTTPS · session cookie", at=(440, 184))
    c.arrow([(540, 240), (588, 240)], ACCENT["security"], label="OIDC", at=(564, 226))
    gx1, gx2 = cols[0] + cw / 2, cols[1] + cw / 2
    c.arrow([(gx1, 328), (gx1, 388)], ACCENT["core"], label="REST /v1/me", at=(gx1, 358))
    c.arrow([(gx2, 328), (gx2, 388)], ACCENT["core"], label="REST /v1/accounts", at=(gx2, 358))
    c.arrow([(cols[1], 430), (cols[0] + cw, 430)], ACCENT["core"])
    c.text(cols[1] - gap / 2, 420, "KYC", 12, ACCENT["core"], 700, "middle")
    fx = cols[2] + cw / 2
    c.arrow([(fx, r1 + ch), (fx, r2)], ACCENT["core"], label="gRPC · 50 ms", at=(fx, (r1 + ch + r2) / 2))
    c.arrow([(520, 328), (520, 350), (fx, 350), (fx, 388)], ACCENT["core"],
            label="REST /v1/transfers", at=(fx - 70, 350))
    c.arrow([(cols[2], 466), (cols[1] + cw, 466)], ACCENT["core"])
    c.text(cols[2] - gap / 2, 456, "holds", 12, ACCENT["core"], 700, "middle")
    c.arrow([(604, 714), (560, 714)], ACCENT["messaging"], dashed=True)
    c.text(582, 706, "CDC", 12, ACCENT["messaging"], 700, "middle")
    c.arrow([(gx1, 686), (gx1, r2 + ch)], ACCENT["messaging"], dashed=True, label="ledger.events",
            at=(gx1, 658))
    c.arrow([(gx2, 686), (gx2, r2 + ch)], ACCENT["messaging"], dashed=True,
            label="customer + payment.events", at=(gx2, 658))

    return c


def arch_legend(t: Theme) -> Canvas:
    c = Canvas(W, 56, t, "Legend", "Colours by language, arrow styles and planned items.")
    items = [("swatch", LANG[k], k) for k in ("Go", "Rust", "Java", "Kotlin", "Python", "TypeScript")]
    legend(c, 20, 24, items)
    legend(c, 20, 46, [("solid", t.muted, "sync call (REST / gRPC)"),
                       ("dashed", t.muted, "async (Kafka topic)"),
                       ("planned", t.muted, "planned, not built yet")])
    return c


# ------------------------------------------------------------------------------------------------
# 2. Sign-in and request flow (built in Phase 2)
# ------------------------------------------------------------------------------------------------
def signin(t: Theme) -> Canvas:
    lanes = [("Browser", "browser", None, ACCENT["client"]),
             ("nginx", None, "nginx", "#009639" if t.name == "light" else "#22C55E"),
             ("edge-gateway", None, "go", LANG["Go"]),
             ("Keycloak", None, "keycloak", ACCENT["security"]),
             ("Valkey", "db", None, ACCENT["data"]),
             ("services", None, "openjdk", LANG["Java"])]
    steps: list[tuple] = [
        ("section", "1 · Sign in"),
        (0, 1, "GET /auth/login", "solid"),
        (1, 2, "proxied with fixed Host", "solid"),
        (2, 0, "302 to Keycloak + state, nonce, PKCE challenge", "solid", "login cookie __Host-pb_login"),
        (0, 3, "user signs in", "solid"),
        (3, 0, "302 /auth/callback?code&state", "solid"),
        (0, 2, "GET /auth/callback (via nginx)", "solid"),
        (2, 3, "code + PKCE verifier → tokens", "solid", "checks state, nonce, iss, aud, azp"),
        (2, 4, "store tokens AES-256-GCM, key = HMAC(id)", "solid"),
        (2, 0, "Set-Cookie __Host-pb_session (HttpOnly, Secure, Strict)", "solid"),
        ("section", "2 · Call an API"),
        (0, 2, "POST /v1/accounts + X-CSRF-Token + Idempotency-Key", "solid"),
        (2, 4, "load session; refresh if < 30 s left", "solid"),
        (2, 5, "Authorization: Bearer <access token>", "solid", "cookies stripped both ways"),
        (5, 5, "ledger → customer GET /v1/me (KYC, same token)", "self"),
        (5, 0, "201 Created (or replayed response)", "solid"),
    ]
    top, row = 118, 36
    nsec = sum(1 for s in steps if s[0] == "section")
    nnotes = sum(1 for s in steps if s[0] != "section" and len(s) > 4)
    h = top + 30 + (len(steps) - nsec) * row + nsec * 34 + nnotes * 16 + 30
    c = Canvas(W, int(h), t, "Sign-in and request flow",
               "Sequence: the browser signs in through the edge gateway using the OpenID Connect "
               "authorization code flow with PKCE against Keycloak. The gateway stores tokens encrypted "
               "in Valkey and gives the browser only an HttpOnly session cookie. API calls carry a CSRF "
               "header; the gateway relays the access token to the ledger and customer services.")
    c.heading(20, 36, "Sign-in and request flow", "Built in Phase 2 · tokens never reach the browser")
    c.pill(860, 30, "Done · Phase 2", ACCENT["done"], 12, solid=True, anchor="end")
    lx = [90 + i * 140 for i in range(len(lanes))]
    for (name, glyph, icon, color), x in zip(lanes, lx):
        w = 128
        c.rect(x - w / 2, 66, w, 38, r=10, fill=t.card, stroke=color, sw=1.3, shadow=True)
        if icon:
            c.icon(icon, x - w / 2 + 10, 76, 18, color)
        else:
            c.glyph(glyph or "browser", x - w / 2 + 10, 76, 18, color)
        c.text(x - w / 2 + 34, 90, name, 12, t.text, 700)
        c.add(f'<line x1="{x}" y1="104" x2="{x}" y2="{h - 24}" stroke="{t.border}" stroke-width="1.4" '
              f'stroke-dasharray="3 4"/>')
    y = top + 10
    for s in steps:
        if s[0] == "section":
            y += 6
            c.rect(20, y - 2, 840, 24, r=6, fill=ACCENT["edge"], opacity=t.tint)
            c.text(32, y + 14, s[1], 12, ACCENT["edge"], 800)
            y += 34
            continue
        a, b, label, kind = s[:4]
        note = s[4] if len(s) > 4 else None
        color = t.text if t.name == "light" else "#CBD5E1"
        if kind == "self":
            x = lx[a]
            c.add(f'<path d="M{x} {y} h28 v16 h-24" fill="none" stroke="{color}" stroke-width="1.4" '
                  f'marker-end="url(#{c.marker(color)})"/>')
            c.text(x - 8, y + 12, label, 12, t.text, 500, "end")
        else:
            x1, x2 = lx[a], lx[b]
            d = 1 if x2 > x1 else -1
            c.arrow([(x1 + 4 * d, y + 8), (x2 - 4 * d, y + 8)], color, width=1.4)
            mid = (x1 + x2) / 2
            tw = text_width(label, 12) + 10
            c.rect(mid - tw / 2, y - 9, tw, 15, r=4, fill=t.panel)
            c.text(mid, y + 2, label, 12, t.text, 500, "middle")
            if note:
                c.text(mid, y + 27, note, 12, ACCENT["security"], 600, "middle")
                y += 16
        y += row
    return c


# ------------------------------------------------------------------------------------------------
# 3. Transfer saga (planned, Phase 3)
# ------------------------------------------------------------------------------------------------
def saga(t: Theme) -> Canvas:
    c = Canvas(W, 560, t, "Transfer saga (Phase 3)",
               "State machine of the transfer saga in payment-service: INITIATED, SCREENING with a gRPC "
               "call to the Rust fraud scorer (50 ms deadline, fallback rule), RESERVING a hold in the "
               "ledger, SETTLING, then COMPLETED; REJECTED, HELD_FOR_REVIEW (an analyst approves or "
               "rejects) or FAILED otherwise, with the hold released as compensation. Ledger commands "
               "are REST calls under payment-service's own identity and are idempotent per transfer; a "
               "recovery job resumes transfers that stopped moving.")
    c.heading(20, 36, "Transfer saga", "Orchestrated by payment-service · ADR 0003, 0005, 0009")
    c.pill(860, 30, "Built · Phase 3", ACCENT["done"], 12, solid=True, anchor="end")
    ok, bad, warn = ACCENT["core"], ACCENT["security"], ACCENT["planned"]
    col = t.text if t.name == "light" else "#CBD5E1"

    def state(x: float, y: float, name: str, color: str, sub: str = "", w: float = 150) -> None:
        c.rect(x, y, w, 48 if sub else 38, r=19, fill=t.card, stroke=color, sw=1.6, shadow=True)
        c.text(x + w / 2, y + 24 if sub else y + 24, name, 13, color, 800, "middle")
        if sub:
            c.text(x + w / 2, y + 40, sub, 12, t.muted, 500, "middle")

    y0 = 100
    xs = [24, 198, 372, 546, 720]
    state(xs[0], y0, "INITIATED", ok, "POST /v1/transfers", w=136)
    state(xs[1], y0, "SCREENING", ok, "fraud gRPC", w=150)
    state(xs[2], y0, "RESERVING", ok, "place hold", w=150)
    state(xs[3], y0, "SETTLING", ok, "commit hold", w=150)
    state(xs[4], y0, "COMPLETED", ok, "money moved", w=136)
    c.arrow([(160, y0 + 24), (198, y0 + 24)], col)
    c.arrow([(348, y0 + 24), (372, y0 + 24)], col)
    c.text(360, y0 - 8, "approve", 12, ok, 700, "middle")
    c.arrow([(522, y0 + 24), (546, y0 + 24)], col)
    c.text(534, y0 - 8, "held", 12, ok, 700, "middle")
    c.arrow([(696, y0 + 24), (720, y0 + 24)], col)
    c.text(708, y0 - 8, "committed", 12, ok, 700, "middle")

    y1 = 214
    state(xs[1], y1, "HELD_FOR_REVIEW", warn, "analyst decides", w=150)
    state(24, y1, "REJECTED", bad, "no hold placed", w=136)
    state(xs[3] - 40, y1, "FAILED", bad, "hold released, if any", w=190)
    sx = xs[1] + 75
    c.arrow([(sx, y0 + 48), (sx, y1)], warn)
    c.text(sx + 6, y0 + 82, "review", 12, warn, 700)
    c.arrow([(xs[1] + 10, y0 + 48), (100, y1)], bad)
    c.text(118, y0 + 86, "decline", 12, bad, 700, "end")
    c.arrow([(xs[1], y1 + 24), (160, y1 + 24)], bad)
    c.text(179, y1 + 16, "reject", 12, bad, 700, "middle")
    c.arrow([(xs[1] + 150, y1 + 10), (xs[2] + 40, y0 + 48)], ok)
    c.text(xs[1] + 158, y1 - 2, "approve", 12, ok, 700)
    c.arrow([(xs[2] + 110, y0 + 48), (xs[3] - 10, y1)], bad)
    c.text(xs[2] + 128, y0 + 76, "rejected", 12, bad, 700)
    c.arrow([(xs[3] + 75, y0 + 48), (xs[3] + 75, y1)], bad)
    c.text(xs[3] + 81, y0 + 86, "commit rejected", 12, bad, 700)

    # Mechanics panel
    py = 306
    c.rect(20, py, 840, 238, r=14, fill=t.card, stroke=t.border)
    c.text(36, py + 26, "HOW EACH STEP TALKS", 12, ACCENT["edge"], 800)
    boxes = [
        ("fraud-service", "rust", LANG["Rust"], 36, ["gRPC Score, 50 ms deadline", "fallback: small → flag, large → hold"]),
        ("payment-service", "openjdk", LANG["Java"], 316, ["saga state + outbox row", "in one local transaction"]),
        ("ledger-service", "openjdk", LANG["Java"], 596, ["holds idempotent per transfer", "journal debit = credit"]),
    ]
    for name, icon, color, x, lines in boxes:
        c.rect(x, py + 40, 248, 78, r=10, fill=t.panel, stroke=color, sw=1.2)
        c.icon(icon, x + 12, py + 50, 18, color)
        c.text(x + 38, py + 64, name, 13, t.text, 700)
        for i, line in enumerate(lines):
            c.text(x + 12, py + 88 + i * 17, line, 12, t.muted)
    c.arrow([(316, py + 70), (284, py + 70)], col)
    c.text(300, py + 92, "gRPC", 12, col, 700, "middle")
    c.arrow([(564, py + 70), (596, py + 70)], col)
    c.text(580, py + 92, "REST", 12, col, 700, "middle")
    # Topic lane
    ty = py + 140
    c.rect(36, ty, 808, 34, r=8, fill=ACCENT["security"], opacity=t.tint + 0.04, stroke=ACCENT["security"], sw=0.8)
    c.glyph("lock", 46, ty + 8, 18, ACCENT["security"])
    c.text(72, ty + 22, "Ledger holds: reserve · commit · release, as payment-service (role ledger-commands)", 12, t.text, 600)
    c.rect(36, ty + 42, 808, 34, r=8, fill=ACCENT["edge"], opacity=t.tint + 0.04, stroke=ACCENT["edge"], sw=0.8)
    c.glyph("play", 46, ty + 50, 18, ACCENT["edge"])
    c.text(72, ty + 64, "Recovery: every 15 s, one worker claims transfers idle > 30 s and resumes them", 12, t.text, 600)
    return c


# ------------------------------------------------------------------------------------------------
# 4. Event flow
# ------------------------------------------------------------------------------------------------
def events(t: Theme) -> Canvas:
    c = Canvas(W, 600, t, "Event flow",
               "Producers write events to an outbox table in the same transaction as their state change: "
               "customer-service (registration and KYC), ledger-service (accounts, deposits and holds) and "
               "payment-service (transfer states). Debezium reads each outbox through logical replication "
               "and publishes to Kafka. notification-service consumes customer and payment events through "
               "an inbox, and insights-service consumes ledger events the same way; failures go to .retry "
               "topics and, after four attempts, to .dlq.")
    c.heading(20, 36, "Event flow", "Outbox → Debezium → Kafka → consumers, with retry and dead-letter topics")
    pc = planned_color(t)
    col = t.text if t.name == "light" else "#CBD5E1"
    # producers
    c.text(20, 84, "PRODUCERS (outbox table)", 12, ACCENT["core"], 800)
    prods = [
        ("customer-service", "kotlin", LANG["Kotlin"], "CustomerRegistered · KYC decisions", None),
        ("ledger-service", "openjdk", LANG["Java"], "AccountOpened · FundsReserved · …", None),
        ("payment-service", "openjdk", LANG["Java"], "TransferInitiated · StateChanged", None),
        ("fraud-service", "rust", LANG["Rust"], "FraudDecisionRecorded", "Phase 3"),
    ]
    for i, (name, icon, color, ev, plan) in enumerate(prods):
        y = 96 + i * 64
        c.card(20, y, 300, 56, name, ev, icon=icon, accent=color, planned=plan)
    # relay
    c.card(352, 192, 160, 56, "Debezium", "pgoutput CDC", glyph="bolt", accent=ACCENT["messaging"])
    for i in range(4):
        y = 124 + i * 64
        c.add(f'<path d="M320 {y} H336 V220" fill="none" stroke="{pc if i > 2 else col}" stroke-width="1.3"/>')
    c.arrow([(336, 220), (352, 220)], col, width=1.3)
    c.text(336, 92, "WAL", 12, t.muted, 700, "middle")
    # topics
    c.text(548, 84, "TOPICS (each + .retry + .dlq)", 12, ACCENT["messaging"], 800)
    topics = ["customer.events", "ledger.commands", "ledger.events", "payment.events", "fraud.decisions"]
    for i, tp in enumerate(topics):
        y = 96 + i * 46
        c.rect(548, y, 312, 38, r=8, fill=t.card, stroke=ACCENT["messaging"], sw=1.2, shadow=True)
        c.icon("apachekafka", 558, y + 10, 18, ACCENT["messaging"])
        c.text(584, y + 24, tp, 13, t.text, 700, mono=True)
        c.pill(850, y + 24, ".retry .dlq", ACCENT["messaging"], 11, anchor="end")
    c.arrow([(512, 220), (548, 220)], ACCENT["messaging"], dashed=True)
    # consumers
    cy = 372
    c.text(20, cy, "CONSUMERS (inbox table, idempotent)", 12, ACCENT["core"], 800)
    cons = [
        ("ledger-service", "openjdk", LANG["Java"], "ledger.commands (if commands go async)", "later"),
        ("payment-service", "openjdk", LANG["Java"], "fraud.decisions (case updates)", "later"),
        ("notification-service", "go", LANG["Go"], "customer.events, payment.events", None),
        ("insights-service", "python", LANG["Python"], "ledger.events (read side)", None),
    ]
    for i, (name, icon, color, tp, plan) in enumerate(cons):
        x = 20 + (i % 2) * 426
        c.card(x, cy + 12 + (i // 2) * 64, 414, 56, name, tp, icon=icon, accent=color, planned=plan)
    c.arrow([(704, 322), (704, 382)], ACCENT["messaging"], dashed=True)
    # retry/dlq explanation
    ry = 528
    c.rect(20, ry, 840, 54, r=10, fill=ACCENT["security"], opacity=t.tint, stroke=ACCENT["security"], sw=0.8)
    c.text(36, ry + 22, "On failure: topic → topic.retry (2 s, 10 s, 50 s) → topic.dlq (kept 28 days) → make replay-dlq",
           12, t.text, 600)
    c.text(36, ry + 41, "Malformed events go straight to .dlq · the inbox makes redelivery and replay safe (ADR 0010, 0011)",
           12, t.muted)
    return c


# ------------------------------------------------------------------------------------------------
# 5. DevSecOps pipeline
# ------------------------------------------------------------------------------------------------
def pipeline(t: Theme) -> Canvas:
    c = Canvas(W, 558, t, "DevSecOps pipeline",
               "Every push and pull request runs seven GitHub Actions workflows (including docs checks): CI builds and tests each "
               "language, lints contracts and the Helm chart, boots the platform with Docker Compose and runs Playwright "
               "journeys, chaos and security journeys; Performance runs k6 against the SLOs and DAST runs OWASP ZAP; "
               "then SonarQube Cloud checks the quality gate. Security runs gitleaks, Semgrep, "
               "Trivy, Checkov, hadolint and dependency review. CodeQL analyses six languages. On main, "
               "images are scanned, get an SBOM, are pushed to GHCR and signed with cosign.")
    c.heading(20, 36, "DevSecOps pipeline", "Seven workflows on every pull request · all actions pinned by SHA")
    col = t.text if t.name == "light" else "#CBD5E1"
    langs = [("Go ×3 modules", "go", LANG["Go"], "gofmt · vet · race tests · golangci-lint · gosec · govulncheck"),
             ("Rust", "rust", LANG["Rust"], "fmt · clippy -D warnings · tests · cargo-deny"),
             ("Python", "python", LANG["Python"], "ruff · mypy · bandit · pytest · pip-audit"),
             ("TypeScript", "typescript", LANG["TypeScript"], "client = OpenAPI · eslint · tsc · vitest · audit"),
             ("Java + Kotlin", "gradle", LANG["Java"], "Gradle build · JUnit · ArchUnit · Testcontainers · JaCoCo")]
    c.zone(20, 72, 540, 300, "ci.yml · build and test", ACCENT["cicd"])
    for i, (name, icon, color, what) in enumerate(langs):
        y = 100 + i * 52
        c.rect(34, y, 512, 44, r=10, fill=t.card, stroke=color, sw=1.2, shadow=True)
        c.icon(icon, 44, y + 12, 20, color)
        c.text(74, y + 19, name, 13, t.text, 700)
        c.text(74, y + 36, what, 12, t.muted)
    c.zone(576, 72, 284, 300, "security.yml · codeql.yml", ACCENT["security"])
    sec = [("gitleaks", "full git history"), ("Semgrep", "SAST"), ("Trivy", "deps + misconfig"),
           ("Checkov", "IaC"), ("hadolint", "Dockerfiles"), ("Dependency review", "on PRs"),
           ("CodeQL", "6 languages incl. Actions")]
    for i, (name, what) in enumerate(sec):
        y = 104 + i * 38
        c.rect(590, y, 256, 32, r=8, fill=t.card, stroke=t.border, shadow=True)
        c.glyph("shield", 598, y + 6, 20, ACCENT["security"])
        c.text(626, y + 21, name, 13, t.text, 700)
        c.text(836, y + 21, what, 12, t.muted, 500, "end")
    # stage 2
    y2 = 392
    c.zone(20, y2, 840, 82, "Then: ci.yml, performance.yml, dast.yml", ACCENT["cicd"])
    stages = [("Contracts · Helm", "lint, schemas, kind"), ("Compose + E2E", "journeys, chaos, security"),
              ("k6 + OWASP ZAP", "SLOs under load, DAST"), ("SonarQube Cloud", "quality gate")]
    x = 34
    for i, (a, b) in enumerate(stages):
        w = 186
        c.rect(x, y2 + 28, w, 44, r=8, fill=t.card, stroke=ACCENT["cicd"], sw=1)
        c.text(x + 12, y2 + 46, a, 13, t.text, 700)
        c.text(x + 12, y2 + 63, b, 12, t.muted)
        if i < len(stages) - 1:
            c.arrow([(x + w + 2, y2 + 50), (x + w + 18, y2 + 50)], col, width=1.3)
        x += w + 20
    # stage 3
    y3 = 488
    c.zone(20, y3, 840, 56, "images.yml · main only", ACCENT["done"])
    chain = ["build 8 images", "Trivy gate", "SBOM (CycloneDX)", "push GHCR", "cosign keyless sign"]
    x = 34
    for i, s in enumerate(chain):
        w = c.pill(x, y3 + 44, s, ACCENT["done"], 12)
        if i < len(chain) - 1:
            c.arrow([(x + w + 4, y3 + 39), (x + w + 22, y3 + 39)], col, width=1.3)
        x += w + 28
    return c


# ------------------------------------------------------------------------------------------------
# 6. Testing pyramid
# ------------------------------------------------------------------------------------------------
def pyramid(t: Theme) -> Canvas:
    c = Canvas(W, 470, t, "Testing pyramid",
               "From bottom to top: unit tests in every language; architecture tests with ArchUnit; "
               "integration tests with Testcontainers PostgreSQL; contract checks of OpenAPI, Protobuf "
               "and Avro plus a generated TypeScript client; Playwright end-to-end and chaos journeys "
               "(ledger and Kafka outages) and security journeys, with read-side reconciliation; at the top, "
               "k6 load tests judged by the SLOs, nightly chaos under load, and OWASP ZAP as a signed-in "
               "customer. Property-based tests in every language, consumer-driven event contracts and "
               "mutation testing of the fraud scoring and the web app complete it.")
    c.heading(20, 36, "Testing pyramid", "Every layer runs in CI")
    layers = [
        ("Load · DAST", "k6 under SLO gates · nightly chaos · ZAP", None, "bolt"),
        ("End-to-end", "Playwright: journeys, chaos, security (IDOR, CSRF); reconciled", None, "play"),
        ("Contract", "OpenAPI, buf, Avro, TS client drift · consumer-driven event contracts", None, "stack"),
        ("Integration", "PostgreSQL: holds under concurrency, saga, recovery, read-side projection", None, "db"),
        ("Architecture", "ArchUnit: hexagonal layers in customer, ledger, payment", None, "stack"),
        ("Unit", "Six languages · property-based and fuzz tests · mutation-tested", None, "bolt"),
    ]
    colors = ["#F43F5E", "#8B5CF6", "#0EA5E9", "#3B82F6", "#14B8A6", "#10B981"]
    base_y, lh = 74, 58
    cx = 440
    for i, (name, what, plan, glyph) in enumerate(layers):
        y = base_y + i * lh
        half_top = 130 + i * 50
        half_bot = 130 + (i + 1) * 50
        color = colors[i]
        pts = f"{cx - half_top},{y} {cx + half_top},{y} {cx + half_bot},{y + lh - 6} {cx - half_bot},{y + lh - 6}"
        dash = ' stroke-dasharray="6 4"' if plan else ""
        op = t.tint + (0.02 if plan else 0.12)
        c.add(f'<polygon points="{pts}" fill="{color}" fill-opacity="{op:.2f}" stroke="{color}" '
              f'stroke-width="1.4"{dash} stroke-linejoin="round"/>')
        c.text(cx, y + 22, name, 14, t.text, 800, "middle")
        c.text(cx, y + 40, what, 12, t.muted, 500, "middle")
        if plan:
            c.pill(cx + half_top + 22, y + 26, f"Planned · {plan}", ACCENT["planned"], 11)
    c.text(20, 444, "Mutation testing: cargo-mutants (fraud scoring) and Stryker (web app), weekly and on change.",
           12, t.muted)
    return c


# ------------------------------------------------------------------------------------------------
# Roadmap timeline
# ------------------------------------------------------------------------------------------------
PHASES = [
    (1, "Foundations", "done", ["Monorepo + contracts", "Local platform", "CI, Sonar, scans"],
     "every service runs; CI green"),
    (2, "Walking skeleton", "done", ["OIDC BFF gateway", "KYC + open account", "Playwright E2E"],
     "sign in → account in E2E"),
    (3, "Transfer saga", "done", ["Saga, recovery, reviews", "Fraud gRPC, outbox relay", "Notifications, DLQ, chaos"],
     "no lost or double money"),
    (4, "Read side and ML", "done", ["CQRS projections", "History + statements", "ONNX fraud model"],
     "projections = ledger totals"),
    (5, "Hardening", "done", ["Tracing, SLO alerts", "k6, chaos, DAST", "Helm on Kubernetes"],
     "SLOs met under load"),
    (6, "Documentation", "done", ["C4, ER, sequence, journeys", "SSE, PII in Vault, mTLS, Kafka TLS", "Property, mutation, contracts"],
     "every service documented"),
]


def roadmap(t: Theme) -> Canvas:
    c = Canvas(W, 470, t, "Roadmap",
               "Six phases. Phase 1 Foundations, Phase 2 Walking skeleton, Phase 3 Transfer saga and "
               "Phase 4 Read side and ML, Phase 5 Hardening and Phase 6 Documentation, with the "
               "remaining hardening items, are done.")
    c.heading(20, 36, "Roadmap", "Six phases · all done")
    # three columns x two rows, connected by a track
    cw, chh = 268, 170
    xs = [20, 306, 592]
    ys = [100, 286]
    ty = 84
    c.add(f'<line x1="40" y1="{ty}" x2="840" y2="{ty}" stroke="{t.border}" stroke-width="3" stroke-linecap="round"/>')
    done_count = sum(1 for phase in PHASES if phase[2] == "done")
    c.add(f'<line x1="40" y1="{ty}" x2="{40 + 800 * done_count / len(PHASES):.0f}" y2="{ty}" stroke="{ACCENT["done"]}" '
          f'stroke-width="3" stroke-linecap="round"/>')
    for i, (n, title, status, items, gate) in enumerate(PHASES):
        x = xs[i % 3]
        y = ys[i // 3]
        done = status == "done"
        progress = status == "progress"
        color = (readable(ACCENT["done"], "#FFFFFF") if done
                 else readable(ACCENT["edge"], "#FFFFFF") if progress else ACCENT["planned"])
        dx = 40 + 800 * (i + 0.5) / 6
        c.add(f'<circle cx="{dx:.1f}" cy="{ty}" r="9" fill="{color if done or progress else t.panel}" stroke="{color}" stroke-width="2.5"/>')
        c.text(dx, ty + 4, str(n), 11, "#FFFFFF" if done or progress else color, 800, "middle")
        c.rect(x, y, cw, chh, r=14, fill=t.card, stroke=color if done or progress else t.border, sw=1.4,
               dash=None if done or progress else "6 4", shadow=True)
        c.add(f'<circle cx="{x + 30}" cy="{y + 30}" r="16" fill="{color}" fill-opacity="{1 if done or progress else 0.18}"/>')
        c.text(x + 30, y + 36, str(n), 15, "#FFFFFF" if done or progress else color, 800, "middle")
        c.text(x + 56, y + 27, f"Phase {n}", 12, t.muted, 700)
        c.text(x + 56, y + 44, title, 15, t.text, 800)
        c.pill(x + cw - 12, y + 28, "Done" if done else "In progress" if progress else "Planned", color, 11,
               solid=done or progress, anchor="end")
        for j, it in enumerate(items):
            iy = y + 74 + j * 20
            c.add(f'<circle cx="{x + 22}" cy="{iy - 4}" r="3" fill="{color}"/>')
            c.text(x + 32, iy, it, 12, t.text, 500)
        c.add(f'<line x1="{x + 14}" y1="{y + 128}" x2="{x + cw - 14}" y2="{y + 128}" stroke="{t.border}"/>')
        c.text(x + 14, y + 150, "Exit:", 12, color, 800)
        c.text(x + 50, y + 150, gate, 12, t.muted, 500)
    return c


DIAGRAMS: dict[str, Callable[[Theme], Canvas]] = {
    "hero": hero,
    "architecture": architecture,
    "legend": arch_legend,
    "signin-flow": signin,
    "transfer-saga": saga,
    "event-flow": events,
    "devsecops-pipeline": pipeline,
    "testing-pyramid": pyramid,
    "roadmap": roadmap,
}


def render_all() -> dict[Path, str]:
    files: dict[Path, str] = {}
    for name, fn in DIAGRAMS.items():
        for theme in (LIGHT, DARK):
            files[OUT / f"{name}-{theme.name}.svg"] = fn(theme).render()
    return files


def main(argv: list[str]) -> int:
    files = render_all()
    if "--check" in argv:
        stale = [p.name for p, s in files.items() if not p.exists() or p.read_text() != s]
        if stale:
            print("Diagrams are stale; run python3 docs/diagrams/src/diagrams.py:", *stale, sep="\n  ")
            return 1
        print(f"{len(files)} diagrams up to date")
        return 0
    for path, svg in files.items():
        path.write_text(svg)
    print(f"wrote {len(files)} files to {OUT}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
