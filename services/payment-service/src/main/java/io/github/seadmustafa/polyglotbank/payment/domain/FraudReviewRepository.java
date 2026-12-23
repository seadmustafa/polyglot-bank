package io.github.seadmustafa.polyglotbank.payment.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for analyst reviews of held transfers. */
public interface FraudReviewRepository {

  void open(
      UUID transferId, double score, List<String> reasonCodes, String modelVersion, Instant heldAt);

  /** The review, locked for the rest of the transaction. */
  Optional<FraudReview> lockByTransferId(UUID transferId);

  Optional<FraudReview> findByTransferId(UUID transferId);

  void decide(UUID transferId, String decision, String note, String analyst, Instant at);

  /** Reviews waiting for a decision, oldest first. */
  List<FraudReview> pending(int limit);
}
