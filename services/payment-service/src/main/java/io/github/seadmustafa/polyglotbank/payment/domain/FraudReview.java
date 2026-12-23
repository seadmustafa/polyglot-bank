package io.github.seadmustafa.polyglotbank.payment.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A transfer held for an analyst, and the analyst's decision once made. */
public record FraudReview(
    UUID transferId,
    Money amount,
    double score,
    List<String> reasonCodes,
    String modelVersion,
    Instant heldAt,
    String decision,
    String decidedBy,
    Instant decidedAt) {}
