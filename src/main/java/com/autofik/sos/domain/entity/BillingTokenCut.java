package com.autofik.sos.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * One billing token owed by a completed SOS job, see V11__billing_token_cut.sql. Rows are written
 * and moved on by native statements in {@code BillingTokenCutRepository}; plain ids, no relations.
 */
@Entity
@Table(name = "billing_token_cut")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BillingTokenCut {

  public enum Side {
    CUSTOMER,
    MECHANIC
  }

  public enum State {
    /** Not cut yet; the fast path or the sweep will try it. */
    DUE,
    CUT,
    /** Billing answered for good that the plan cannot pay. */
    REFUSED,
    /** Billing was off when the cut was tried. */
    SKIPPED,
    /** Still not cut after the give-up age; needs a manual look. */
    GAVE_UP
  }

  /** The job event that owes the cut. */
  public enum Reason {
    COMPLETED,
    CANCELLED,
    RELEASED
  }

  /** {@code <sosId>:customer} or {@code <sosId>:mechanic}; sent to Billing on every attempt. */
  @Id
  @Column(name = "request_id", length = 80, updatable = false, nullable = false)
  private String requestId;

  @Column(name = "sos_id", nullable = false)
  private UUID sosId;

  @Enumerated(EnumType.STRING)
  @Column(name = "side", length = 16, nullable = false)
  private Side side;

  @Column(name = "billed_id", nullable = false)
  private UUID billedId;

  @Enumerated(EnumType.STRING)
  @Column(name = "state", length = 16, nullable = false)
  private State state;

  @Column(name = "attempts", nullable = false)
  private int attempts;

  @Column(name = "next_attempt_at", nullable = false)
  private LocalDateTime nextAttemptAt;

  @Column(name = "last_error", length = 300)
  private String lastError;

  @Column(name = "created_at", nullable = false)
  private LocalDateTime createdAt;

  @Column(name = "done_at")
  private LocalDateTime doneAt;

  @Enumerated(EnumType.STRING)
  @Column(name = "reason", length = 16, nullable = false)
  private Reason reason;

  /**
   * Tokens to cut; fixed at insert so every retry sends the same amount to Billing. Null only for a
   * row an old pod wrote; the configured amount is used then.
   */
  @Column(name = "amount")
  private Integer amount;
}
