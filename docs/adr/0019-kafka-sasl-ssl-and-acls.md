# 19. Kafka over TLS with a user and ACLs per client

- Status: Accepted
- Date: 2026-12-18

## Context

Every Kafka listener was `PLAINTEXT`, and the broker had no authorizer. Anything on the network
could read every event and write to any topic: forge a `TransferStateChanged`, replay a customer's
events, or fill a dead-letter topic. Network policies narrow who can connect, but not what a
connected client may do, and they do not exist in Docker Compose.

## Decision

- **Every listener is `SASL_SSL`**: the client listener, the host listener and the controller
  listener. The broker's certificate is signed by a local CA that a one-shot `kafka-certs`
  container makes with `keytool` into a volume ([`certs.sh`](../../platform/kafka/certs.sh)); clients
  trust that CA and check the broker's name.
- **One user per client, SASL/PLAIN.** `connect`, `schema-registry`, `notification-service` and
  `insights-service`, each with its own generated password (`make env`); `admin` for the broker
  itself and for operators. PLAIN only ever travels inside TLS. SCRAM would keep the passwords out
  of the broker's configuration, but in KRaft mode its users must be created through a running
  admin client after the broker starts; PLAIN keeps the start-up order simple, and the passwords
  are already secrets in the same `.env`.
- **The `StandardAuthorizer` with deny by default.** Only `admin` is a super user.
  [`create-topics.sh`](../../platform/kafka/create-topics.sh) grants each user exactly its topics
  and groups: Connect writes the three event topics and owns its `_connect-` topics;
  notification-service reads `customer.events` and `payment.events` and owns their retry and
  dead-letter copies; insights-service does the same for `ledger.events`; Schema Registry owns
  `_schemas`.
- **Clients refuse half a configuration.** A username without a CA file, or a password without
  a username, stops the service at start-up instead of sending a password in the clear.
- **Operator tools run inside the broker container** with an admin client configuration that the
  broker writes to its own `/tmp` at start-up; the admin password is never in a shared volume.

## Consequences

- A container on the network without credentials cannot connect; a client with credentials can
  touch only its own topics. A stolen notification-service password cannot forge ledger events.
- Two more moving parts locally (the CA volume and the ACL step), both created by `docker compose
  up` and `make init` without manual steps. Deleting the `kafka-certs` volume makes a new CA; the
  clients pick it up on restart.
- Kubernetes installs bring their own broker certificates and users; the chart passes each client
  its user, password and CA (`global.kafka.caFrom`).
- Service-to-service HTTP and gRPC are not covered here; they are the other half of the Phase 6
  transport security item.
