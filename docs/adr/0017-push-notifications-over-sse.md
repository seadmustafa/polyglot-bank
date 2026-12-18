# 17. Push notifications over server-sent events, fanned out with PostgreSQL LISTEN/NOTIFY

- Status: Accepted
- Date: 2026-12-18

## Context

The web app polled `GET /v1/notifications` every five seconds ([ADR 10](0010-notifications-from-events.md)).
That is up to five seconds late, and it is a request per open tab every five seconds whether or not
anything happened. Customers should see "Transfer sent" as soon as it is stored.

The constraints:

- The browser holds no token; everything goes through nginx and the gateway's session
  ([ADR 6](0006-gateway-as-token-handler.md)). Every server on the way has timeouts built for
  short requests: the gateway's and the services' `WriteTimeout` is 15 seconds.
- notification-service runs more than one replica. The replica that consumes an event is usually
  not the one holding the customer's connection.
- The gateway's access token lives five minutes; a connection opened with it must not live much
  longer.
- Only the server talks; the browser never sends anything on the connection.

## Decision

- **Server-sent events**, not WebSockets: one-way, plain HTTP through every proxy, cookies sent by
  the browser's `EventSource`, which also reconnects by itself. `GET /v1/notifications/stream`
  sends `ready` when it opens, `notification` for each new one and `resync` when messages may have
  been missed.
- **The stream is a hint; the table is the record.** On `ready` and `resync` the app reloads the
  list. Nothing has to be replayed exactly, so there are no cursors to get wrong.
- **PostgreSQL LISTEN/NOTIFY fans out across replicas.** The transaction that stores a
  notification also calls `pg_notify('notifications', '<customer>:<id>')`. PostgreSQL delivers it
  only after the commit, in commit order, to every listening replica, so a rolled-back write is
  never announced. Each replica loads the row and hands it to the streams it holds for that
  customer. No new infrastructure: the database is already there.
- **Bounded everywhere.** A stream ends after four minutes (the browser reconnects through the
  gateway, which refreshes the token); each write has its own 10-second deadline, replacing the
  server's `WriteTimeout`; a comment every 15 seconds keeps proxies from closing an idle stream; a
  customer may hold five streams per replica (`STREAMS_PER_CUSTOMER`), and the sixth gets `429`;
  a stream that falls 32 messages behind gets one `resync` instead of an unbounded queue.
- **The gateway streams only the stream path.** For `GET /v1/notifications/stream` it lifts the
  write deadline to five minutes; Go's reverse proxy flushes `text/event-stream` as it arrives.
  nginx has a location for the path with buffering off, and the service sends
  `X-Accel-Buffering: no` for the ingress controller.

## Consequences

- Notifications appear as soon as they commit; an idle tab costs a comment every 15 seconds
  instead of a request every five. The list still polls when `EventSource` is missing or while
  the stream reconnects.
- A listener that loses its database connection resyncs every stream on reconnect, so a gap
  costs one reload per tab, not a missed message.
- Long-lived connections count against connection limits on every hop; the per-customer cap and
  the four-minute lifetime keep that bounded, and the DAST scan skips the path (a response lasts
  minutes).
- `pg_notify` payloads are limited to 8,000 bytes and only ids travel, so this does not limit the
  notification's size. If notification volume ever outgrows one database's NOTIFY throughput, a
  Kafka topic per replica or Valkey pub/sub would replace it behind the same `push.Hub`.
