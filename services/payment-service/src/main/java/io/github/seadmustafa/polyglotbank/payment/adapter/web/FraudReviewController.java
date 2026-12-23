package io.github.seadmustafa.polyglotbank.payment.adapter.web;

import io.github.seadmustafa.polyglotbank.payment.domain.FraudReview;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.seadmustafa.polyglotbank.payment.application.TransferOrchestrator;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Back-office review of held transfers (analyst role). Decisions are kept with the analyst id. */
@RestController
@RequestMapping("/v1/fraud/reviews")
class FraudReviewController {

  private final TransferService transfers;
  private final TransferOrchestrator orchestrator;

  FraudReviewController(TransferService transfers, TransferOrchestrator orchestrator) {
    this.transfers = transfers;
    this.orchestrator = orchestrator;
  }

  enum Decision {
    APPROVE,
    REJECT
  }

  record DecisionRequest(
      @NotNull Decision decision, @NotBlank @Size(min = 5, max = 500) @Pattern(regexp = "^[^<>]*$") String note) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record FraudReviewResponse(
      UUID transferId,
      TransferController.MoneyResponse amount,
      double score,
      List<String> reasonCodes,
      String modelVersion,
      Instant heldAt,
      String decision,
      String decidedBy,
      Instant decidedAt) {

    static FraudReviewResponse of(FraudReview review) {
      return new FraudReviewResponse(
          review.transferId(),
          TransferController.MoneyResponse.of(review.amount()),
          review.score(),
          review.reasonCodes(),
          review.modelVersion(),
          review.heldAt(),
          review.decision(),
          review.decidedBy(),
          review.decidedAt());
    }
  }

  record FraudReviewListResponse(List<FraudReviewResponse> items) {}

  @GetMapping
  FraudReviewListResponse pending(@RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
    return new FraudReviewListResponse(
        transfers.pendingReviews(limit).stream().map(FraudReviewResponse::of).toList());
  }

  @PostMapping("/{transferId}/decision")
  FraudReviewResponse decide(
      JwtAuthenticationToken auth, @PathVariable UUID transferId, @Valid @RequestBody DecisionRequest body) {
    return FraudReviewResponse.of(
        orchestrator.decide(transferId, body.decision() == Decision.APPROVE, body.note(), auth.getName()));
  }
}
