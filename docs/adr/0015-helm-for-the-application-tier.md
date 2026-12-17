# 15. One Helm chart for the application tier, with stateful services outside it

- Status: Accepted
- Date: 2026-12-16

## Context

The bank runs on Docker Compose for development and CI. Phase 5 adds Kubernetes. The question is
what the chart owns. Postgres, Kafka with Kafka Connect, Valkey, Keycloak and the telemetry stack
each have mature operators or managed offerings (CloudNativePG, Strimzi, cloud databases), with
their own backup, upgrade and failover stories. Bundling them into the application chart would
couple the bank's release cadence to theirs and make every application upgrade a risk to its data.

## Decision

- **`deploy/helm/polyglot-bank` deploys the eight application components only.** Stateful and
  shared services are reached by address, configured once under `global` (Postgres, Kafka, Valkey,
  OIDC, SMTP, OTLP). Each component reads its secrets from a Kubernetes Secret named after it,
  created by whatever the cluster uses (External Secrets from Vault, Sealed Secrets); values never
  hold secrets.
- **One release per namespace, Services named after components**, so the services and nginx address
  each other exactly as they do in Compose and the same images run unchanged.
- **Images by immutable tag or digest.** The chart refuses to render without `global.image.tag`
  and prefers a per-component digest from `global.image.digests`, so a release runs exactly the
  image the Images workflow scanned and signed.
- **Hardened by default.** Every pod runs as the non-root user its image was built for, with a
  read-only root filesystem, no capabilities, no privilege escalation, the RuntimeDefault seccomp
  profile and no service account token. It meets the "restricted" Pod Security Standard.
- **Default-deny network policies, derived from the call graph.** Each component lists the
  components it calls and the platform services it needs; the chart turns that into ingress and
  egress rules. Only payment-service may reach fraud-service, only on gRPC. Only the ingress
  controller reaches the web app, which proxies to the gateway on the same origin.
- **The customer's address survives the ingress.** The web app's nginx believes `X-Forwarded-For`
  only from the cluster's private ranges, which network policies limit to the ingress controller,
  so the gateway's sign-in rate limit is per customer and not per ingress pod.
- **Availability.** Rolling updates never take a ready replica away (`maxUnavailable: 0`),
  replicas spread over nodes and zones, every component has a disruption budget, and stateless
  services autoscale on CPU. CPU limits are left off on purpose: a CFS quota throttles JVM and Go
  services in bursts and hurts the tail latency our SLOs measure. Memory limits stay.
- **Checked in CI**: `helm lint --strict`, schema validation of the rendered manifests against
  Kubernetes 1.30 and 1.34 (kubeconform), Checkov on the rendered manifests, and a kind cluster's
  API server admitting them into a namespace that enforces the restricted standard.

## Consequences

- Installing the bank needs its platform services first; docs/operations.md lists them, the
  Secrets and keys each component expects, and the connector setup.
- Kafka Connect and the outbox connectors stay with the platform, as in Compose. Registering the
  connectors is a deployment step, not a chart hook, so it can be ordered after the service
  migrations ([ADR 13](0013-one-trace-per-transfer.md)).
- The in-memory fraud history ([ADR 12](0012-fraud-model-onnx-hand-over.md)) is per replica.
  fraud-service runs a fixed two replicas for availability, with autoscaling off; each sees about
  half of a customer's transfers, so velocity features are weaker than with one instance. A shared
  store (Valkey) is the open Phase 4 decision that would lift this.
- Network policies only take effect with a CNI that enforces them (Calico, Cilium and most managed
  offerings do).
