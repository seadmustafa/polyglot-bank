package io.github.seadmustafa.polyglotbank.payment.domain;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** Legal state transitions for the hand-built transfer saga. */
public enum TransferState {
  INITIATED,
  SCREENING,
  HELD_FOR_REVIEW,
  RESERVING,
  SETTLING,
  COMPLETED,
  REJECTED,
  FAILED;

  private static final Map<TransferState, Set<TransferState>> NEXT =
      Map.of(
          INITIATED, EnumSet.of(SCREENING, FAILED),
          SCREENING, EnumSet.of(RESERVING, HELD_FOR_REVIEW, REJECTED, FAILED),
          HELD_FOR_REVIEW, EnumSet.of(RESERVING, REJECTED, FAILED),
          RESERVING, EnumSet.of(SETTLING, FAILED),
          SETTLING, EnumSet.of(COMPLETED, FAILED),
          COMPLETED, EnumSet.noneOf(TransferState.class),
          REJECTED, EnumSet.noneOf(TransferState.class),
          FAILED, EnumSet.noneOf(TransferState.class));

  public boolean canTransitionTo(TransferState next) {
    return NEXT.get(this).contains(next);
  }
}
