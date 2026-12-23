package io.github.seadmustafa.polyglotbank.payment.domain;

import java.time.Instant;
import java.util.UUID;

/** A transfer still in its saga, with the time it last moved. */
public record InFlightTransfer(UUID transferId, Instant updatedAt) {}
