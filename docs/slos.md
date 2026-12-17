# Service level objectives

What the bank promises its customers, how it is measured, and what happens when a promise is at
risk. The design is in [ADR 14](adr/0014-slos-and-the-performance-gate.md).

## The objectives

All four are measured over a rolling 30 days from OpenTelemetry histograms, the same ones the
traces come from ([ADR 13](adr/0013-one-trace-per-transfer.md)).

| SLO | Objective | Good event | Error budget over 30 days |
| --- | --- | --- | --- |
| `api-availability` | 99.9% | A `/v1` request through the gateway that does not end in a 5xx | 43 minutes of full outage |
| `api-latency` | 99% | A `/v1` request answered within 500 ms | 1 request in 100 may be slower |
| `transfer-latency` | 99% | `POST /v1/transfers` answered within 1 s, fraud check and ledger hold included | 1 transfer in 100 may be slower |
| `fraud-latency` | 99.9% | A fraud score returned within 25 ms, half of payment-service's 50 ms deadline | 1 score in 1,000 may be slower |

Why these numbers:

- **Availability counts only server errors.** A 4xx is the customer's request being refused on
  purpose (validation, CSRF, rate limits, someone else's account), not the bank failing.
- **Transfers get their own, looser latency objective** because a transfer does real work in four
  services before it answers. Reads should be much faster.
- **The fraud objective sits at half the saga's deadline.** Above 50 ms the saga falls back to
  review ([ADR 5](adr/0005-fraud-scorer-fallback.md)); keeping p99.9 under 25 ms leaves room for the
  network and for GC pauses in the caller.

## Where they live

- [`scripts/generate-slo-rules.py`](../scripts/generate-slo-rules.py) is the single definition. It
  writes [`slo.rules.yaml`](../platform/observability/rules/slo.rules.yaml): recording rules for
  every SLO over eight windows, an error budget gauge, and four alerts shared by all SLOs. CI fails
  if the file and the generator disagree.
- [`slo.rules.test.yaml`](../platform/observability/rules/slo.rules.test.yaml) holds promtool unit
  tests: each alert fires when its budget burns fast enough and stays quiet when it does not.
- Grafana, at <http://localhost:3000>, has two provisioned dashboards: **Polyglot Bank / SLOs** (each
  objective over 30 days, error budget left, burn rates, and the indicators behind them) and
  **Polyglot Bank / Services** (requests, errors and p99 per service, Kafka consumers, and calls
  between services). Traces are in Grafana's Explore view, under Tempo.

To change an objective, edit the table in the generator, run it, update the expected values in the
rule tests if they depend on it, and change the table above in the same pull request.

## Alerts

Multi-window, multi-burn-rate alerts, as in chapter 5 of the Google SRE workbook. A burn rate of 1
spends the budget in exactly 30 days.

| Alert | Severity | Burn rate | Long and short window | Meaning |
| --- | --- | --- | --- | --- |
| `SloErrorBudgetBurnFast` | page | 14.4 | 1 h and 5 min | 2% of the month's budget gone in an hour |
| `SloErrorBudgetBurnHigh` | page | 6 | 6 h and 30 min | 5% gone in six hours |
| `SloErrorBudgetBurnSteady` | ticket | 3 | 1 day and 2 h | 10% gone in a day |
| `SloErrorBudgetBurnSlow` | ticket | 1 | 3 days and 6 h | on course to spend the whole budget |

Both windows must be over the threshold: the long one proves the burn is real, the short one stops
the alert soon after the burn ends. With no traffic the ratios are undefined and nothing fires.
What to do when one fires is in [operations](operations.md#when-an-slo-alert-fires).

## Checked under load

The Performance workflow ([`performance.yml`](../.github/workflows/performance.yml)) starts the
whole stack, runs the k6 suite in [`tests/perf`](../tests/perf), and then:

1. [`check-slos.sh`](../scripts/check-slos.sh) reads every SLO's error ratio over the run from
   Prometheus and fails if any is above its budget, or has no traffic at all;
2. [`check-traces.sh`](../scripts/check-traces.sh) fails unless one trace reaches the gateway,
   payment, fraud, ledger, notification and insights services;
3. the read side is reconciled against the ledger and the dead-letter topics must be empty.

Pull requests use the `ci` profile, a few minutes on a shared runner. The nightly run uses `full`
and repeats the chaos journeys under load. See [testing](testing.md#performance) for the profiles.
