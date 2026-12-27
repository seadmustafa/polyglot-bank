# 14. SLOs with burn-rate alerts, and a performance gate that checks them under load

- Status: Accepted
- Date: 2026-12-16

## Context

Phase 5's exit gate is "SLOs met under load". That needs three things the bank did not have:
objectives written down, a way to measure them that production would use too, and load that is
realistic enough for the measurement to mean something. A load test with its own private
thresholds, unconnected to alerting, tends to drift from what operations actually watches.

## Decision

- **Four SLOs over 30 days**, defined once in `scripts/generate-slo-rules.py` and described in
  [docs/slos.md](../slos.md):

  | SLO | Objective | Good event |
  | --- | --- | --- |
  | api-availability | 99.9% | A `/v1` request through the gateway that does not end in a 5xx |
  | api-latency | 99% | A `/v1` request answered within 500 ms |
  | transfer-latency | 99% | `POST /v1/transfers` answered within 1 s, fraud check and hold included |
  | fraud-latency | 99.9% | A fraud score returned within 25 ms, half the saga's 50 ms deadline |

- **Generated Prometheus rules.** The generator writes recording rules for every SLO over eight
  windows under one name (`slo:sli_error:ratio_rate<window>{slo=...}`) and one set of multi-window,
  multi-burn-rate alerts that match on the `slo` label: page at 14.4x over 1 h and 6x over 6 h,
  ticket at 3x over 1 day and 1x over 3 days, each with a short window so the alert stops once the
  burn ends. CI fails if the rules drift from the generator, and promtool unit tests prove that each
  alert fires and clears when it should.
- **Measured from OpenTelemetry histograms**, the same ones the traces come from
  ([ADR 13](0013-one-trace-per-transfer.md)): the gateway's `http.server.request.duration` and
  fraud-service's `rpc.server.call.duration`. The rule bucket boundaries (0.5 s, 1 s, 25 ms) are
  histogram boundaries, so the ratios are exact.
- **k6 drives the load and the SLO rules judge it.** `tests/perf` holds three scripts: fraud
  scoring over gRPC, transfers with reads at a constant arrival rate, and many concurrent browser
  sessions signed in through the real authorization code flow. Each has its own thresholds as an
  early warning, but the gate is `scripts/check-slos.sh`, which reads the SLO error ratios from
  Prometheus after the run. `scripts/check-traces.sh` then checks that the load left complete
  traces.
- **Three profiles.** `ci` runs on every pull request in a few minutes on a shared runner. `full`
  runs nightly: 25 transfers and 75 reads a second for 15 minutes, 10,000 sessions, 1,000 fraud
  scores a second. `smoke` proves a script works. The fraud rate was 2,000 until December 2026;
  on the shared runner its slowest 0.1% ranged from 26 to 167 ms across nights, on unchanged code
  too, so the nightly run was always red and could not show a real slowdown. Transfers and reads were
  halved from 50 and 150 the same month: the transfer step failed in seven of eight full runs.
- **Chaos on a schedule.** The nightly run repeats the Phase 3 chaos journeys (a ledger outage in
  the middle of a transfer, and a Kafka outage) under background transfer load, and then proves the
  ledger still reconciles and no message waits in a dead letter queue.

## Consequences

- A pull request that slows a hot path, or makes it fail, fails the Performance workflow with the
  SLO that broke, the same signal an on-call engineer would get.
- Numbers from a shared CI runner are noisy and lower than production hardware would give. The
  objectives are deliberately reachable there; the nightly full profile is the meaningful trend.
- The fraud gate runs from the client side, so it includes the network hop that the server-side
  SLO does not. That makes it stricter, not looser.
- Changing an objective is a one-line change in the generator, reviewed with its rules and alert
  tests in the same pull request.
