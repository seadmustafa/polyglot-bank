# 20. Mutual TLS between services from a service mesh

- Status: Accepted
- Date: 2026-12-18

## Context

Service-to-service calls (the gateway to every service, payment to the ledger and to fraud over
gRPC, notification and insights to customer-service) are plaintext inside the cluster. Network
policies decide who may open a connection, but anyone who can see the traffic can read tokens
and money movements, and a pod that obtains another pod's IP can impersonate it.

Mutual TLS fixes both: each side proves its identity with a certificate, and the traffic is
encrypted. Doing it in the services means TLS servers and clients in Go, Rust, Java, Kotlin and
Python, a certificate authority, short-lived certificates per pod and their rotation, all of it
tested six times.

## Decision

- **Linkerd provides mutual TLS** in Kubernetes. Every pod of the chart is injected with a Linkerd
  proxy (`linkerd.io/inject: enabled`); the proxy takes a workload identity from the pod's
  service account, gets a 24-hour certificate from Linkerd's identity service, and every
  connection between two meshed pods is mutual TLS, with no change to the services.
- **Only authenticated clients get in.** Each pod sets
  `config.linkerd.io/default-inbound-policy: all-authenticated`: a connection without a mesh
  identity is refused by the proxy before it reaches the service. Kubelet probes are allowed by
  Linkerd's probe handling. The web app is the exception (`all-unauthenticated`), because the
  ingress controller is not assumed to be meshed; teams that mesh it switch the web app too.
- **NetworkPolicy still decides who calls whom.** The existing per-component policies
  (`calls` in the values) stay; mTLS adds proof of identity and encryption on top. Each policy
  also lets the proxy reach Linkerd's control plane.
- **Linkerd's CNI plugin is required**, so no init container needs `NET_ADMIN` and the namespace
  keeps the `restricted` Pod Security Standard that the chart is tested against.
- **Docker Compose stays plaintext between services.** It runs on one machine's private bridge
  network; Kafka (ADR 19) and the browser-facing session are still protected there.

## Consequences

- No TLS code, certificates or rotation in the services; identities rotate every day without a
  restart.
- The chart now depends on Linkerd being installed. Without it the annotations do nothing and
  traffic stays plaintext, so the operations guide lists it as a prerequisite, and
  [`check-helm.sh`](../../scripts/check-helm.sh) fails if any Deployment loses its annotations.
- Finer authorization by caller identity (for example, only payment-service may call the ledger's
  reservation endpoints) would use Linkerd's `Server` and `AuthorizationPolicy` resources; today
  that rule is enforced by NetworkPolicy and by the ledger's `ledger-commands` role.
- The end-to-end tests run on Docker Compose and do not exercise the mesh; the chart's render,
  schema and admission checks do.
