package io.github.seadmustafa.polyglotbank.payment.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** The audit trail of each saga step a transfer completed. */
public interface SagaLog {

  void record(UUID transferId, TransferState step, Map<String, Object> detail, Instant at);
}
