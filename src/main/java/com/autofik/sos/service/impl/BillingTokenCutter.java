package com.autofik.sos.service.impl;

import com.autofik.sos.config.BillingConfig;
import com.autofik.sos.domain.entity.BillingTokenCut;
import com.autofik.sos.domain.entity.BillingTokenCut.Reason;
import com.autofik.sos.domain.entity.BillingTokenCut.Side;
import com.autofik.sos.domain.entity.BillingTokenCut.State;
import com.autofik.sos.domain.entity.Mechanic;
import com.autofik.sos.domain.entity.User;
import com.autofik.sos.dto.response.TokenCost;
import com.autofik.sos.exception.PlanRequiredException;
import com.autofik.sos.repository.BillingTokenCutRepository;
import com.autofik.sos.repository.MechanicRepository;
import com.autofik.sos.repository.UserRepository;
import com.autofik.sos.service.BillingClient;
import com.autofik.sos.util.AfterCommit;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Cuts one token from the customer and one from the mechanic once an SOS job is done. The job is
 * already finished, so nothing here may fail it. The request ids are {@code <sosId>:customer} and
 * {@code <sosId>:mechanic}; billing never cuts the same id twice, so a retry is always safe.
 *
 * <p>Two paths, chosen by {@code sos.billing.cut-ledger.enabled}:
 *
 * <ul>
 *   <li>Off (old path): after the commit, each cut runs on its own thread with 3 attempts, then is
 *       only logged and counted. A crash or a long Billing outage loses it.
 *   <li>On (ledger): the completing transaction writes both cuts to {@code billing_token_cut} as
 *       DUE. Right after the commit each is tried once; {@link #sweep} retries what is still DUE
 *       with backoff until it is cut, refused, skipped, or older than {@code
 *       sos.billing.cut-max-age}. The request id is read back from the row on every attempt.
 * </ul>
 */
@Component
@Slf4j
public class BillingTokenCutter {

  static final int ATTEMPTS = 3;
  static final int SWEEP_BATCH = 20;
  // The sweep leaves a new row to the fast path for this long.
  static final Duration FIRST_RETRY = Duration.ofMinutes(2);
  // Billing state unknown (Medusa down): Medusa's answer is cached for 60 s, so ask again after
  // that.
  static final Duration DEFER = Duration.ofMinutes(1);
  static final Duration MAX_BACKOFF = Duration.ofMinutes(60);
  static final Duration OVERDUE = Duration.ofMinutes(30);
  private static final String DEFAULT_CUSTOMER_ROLE = "user";
  private static final String DEFAULT_MECHANIC_ROLE = "mechanic";

  /** What one attempt on a ledger row came to; the sweep stops its batch on the last two. */
  enum Outcome {
    DONE,
    RETRY,
    DEFERRED
  }

  private final BillingActivationService activation;
  private final BillingClient client;
  private final UserRepository userRepository;
  private final MechanicRepository mechanicRepository;
  private final MeterRegistry meters;
  private final BillingTokenCutRepository cuts;
  private final BillingConfig billingConfig;
  private final boolean ledgerEnabled;
  private final boolean sweepEnabled;
  private final Duration maxAge;
  private final BillingConfig.TokenAmounts amounts;
  private final Clock clock;

  @Autowired
  public BillingTokenCutter(
      BillingActivationService activation,
      BillingClient client,
      UserRepository userRepository,
      MechanicRepository mechanicRepository,
      MeterRegistry meters,
      BillingTokenCutRepository cuts,
      BillingConfig billingConfig,
      @Value("${sos.billing.cut-ledger.enabled}") boolean ledgerEnabled,
      @Value("${sos.billing.cut-sweep.enabled}") boolean sweepEnabled,
      @Value("${sos.billing.cut-max-age}") Duration maxAge) {
    this(
        activation,
        client,
        userRepository,
        mechanicRepository,
        meters,
        cuts,
        billingConfig,
        ledgerEnabled,
        sweepEnabled,
        maxAge,
        billingConfig.getTokenAmounts(),
        Clock.systemDefaultZone());
  }

  /** Tests of the old path: no ledger. */
  BillingTokenCutter(
      BillingActivationService activation,
      BillingClient client,
      UserRepository userRepository,
      MechanicRepository mechanicRepository,
      MeterRegistry meters) {
    this(
        activation,
        client,
        userRepository,
        mechanicRepository,
        meters,
        null,
        null,
        false,
        false,
        Duration.ofHours(6),
        new BillingConfig.TokenAmounts(20, 20, 20),
        Clock.systemDefaultZone());
  }

  BillingTokenCutter(
      BillingActivationService activation,
      BillingClient client,
      UserRepository userRepository,
      MechanicRepository mechanicRepository,
      MeterRegistry meters,
      BillingTokenCutRepository cuts,
      BillingConfig billingConfig,
      boolean ledgerEnabled,
      boolean sweepEnabled,
      Duration maxAge,
      BillingConfig.TokenAmounts amounts,
      Clock clock) {
    amounts.requirePositive();
    this.activation = activation;
    this.client = client;
    this.userRepository = userRepository;
    this.mechanicRepository = mechanicRepository;
    this.meters = meters;
    this.cuts = cuts;
    this.billingConfig = billingConfig;
    this.ledgerEnabled = ledgerEnabled;
    this.sweepEnabled = sweepEnabled;
    this.maxAge = maxAge;
    this.amounts = amounts;
    this.clock = clock;
    if (cuts != null) {
      meters.gauge(
          "sos.billing.cut.due", this, c -> c.safeCount(() -> cuts.countByState(State.DUE)));
      meters.gauge(
          "sos.billing.cut.overdue",
          this,
          c -> c.safeCount(() -> cuts.countDueCreatedBefore(c.now().minus(OVERDUE))));
    }
  }

  /**
   * Call inside the transaction that marks the job COMPLETED. Ledger on: records both cuts in that
   * transaction (no Billing or Medusa call here) and tries them after the commit. Ledger off: the
   * old path, after the commit.
   */
  public void onCompleted(UUID sosId, UUID customerId, UUID mechanicId) {
    if (!ledgerEnabled) {
      AfterCommit.run(() -> consumeAsync(sosId, customerId, mechanicId));
      return;
    }
    // BILLING_ENABLED is a local setting; off means nothing is owed, as on the old path.
    if (!billingConfig.isEnabled()) {
      return;
    }
    LocalDateTime now = now();
    LocalDateTime firstRetry = now.plus(FIRST_RETRY);
    cuts.insertDue(
        requestId(sosId, Side.CUSTOMER),
        sosId,
        Side.CUSTOMER.name(),
        customerId,
        firstRetry,
        now,
        amounts.getCompleted());
    cuts.insertDue(
        requestId(sosId, Side.MECHANIC),
        sosId,
        Side.MECHANIC.name(),
        mechanicId,
        firstRetry,
        now,
        amounts.getCompleted());
    AfterCommit.run(() -> processNow(sosId));
  }

  /**
   * Call inside the transaction that cancels the job: one token from the customer. Needs the
   * ledger; the old path has no row to retry from, so nothing is charged without it.
   */
  public void onCancelled(UUID sosId, UUID customerId) {
    charge(
        cancelId(sosId),
        sosId,
        Side.CUSTOMER,
        customerId,
        Reason.CANCELLED,
        amounts.getCancelled());
  }

  /**
   * Call inside the transaction that releases a mechanic: one token from that mechanic. The id
   * carries the mechanic, so a later mechanic completing the same job is still charged.
   */
  public void onReleased(UUID sosId, UUID mechanicId) {
    charge(
        releaseId(sosId, mechanicId),
        sosId,
        Side.MECHANIC,
        mechanicId,
        Reason.RELEASED,
        amounts.getReleased());
  }

  /**
   * What each step still open to the caller would charge them, from the configured amounts; null
   * when billing is off. A cancel or release only charges through the ledger, a completion always.
   */
  public TokenCost tokenCost(boolean canCancel, boolean canRelease) {
    if (!billingConfig.isEnabled()) {
      return null;
    }
    return new TokenCost(
        canCancel && ledgerEnabled ? amounts.getCancelled() : null,
        canRelease && ledgerEnabled ? amounts.getReleased() : null,
        amounts.getCompleted());
  }

  /**
   * Tokens this job charged {@code billedId}, from the ledger; no Billing call. A cut still waiting
   * to reach Billing counts, one that Billing refused, or that was skipped or given up, does not.
   * Null when nothing is recorded: billing or the ledger is off, or this caller owes nothing.
   */
  public Integer tokensCharged(UUID sosId, UUID billedId) {
    if (!ledgerEnabled) {
      return null;
    }
    // By primary key: sos_id has no index of its own.
    List<BillingTokenCut> rows =
        cuts
            .findAllById(
                List.of(
                    requestId(sosId, Side.CUSTOMER),
                    requestId(sosId, Side.MECHANIC),
                    cancelId(sosId),
                    releaseId(sosId, billedId)))
            .stream()
            .filter(row -> row.getBilledId().equals(billedId))
            .toList();
    if (rows.isEmpty()) {
      return null;
    }
    return rows.stream()
        .filter(row -> row.getState() == State.DUE || row.getState() == State.CUT)
        .mapToInt(this::amountOf)
        .sum();
  }

  private void charge(
      String requestId, UUID sosId, Side side, UUID billedId, Reason reason, int amount) {
    if (!ledgerEnabled || !billingConfig.isEnabled()) {
      return;
    }
    LocalDateTime now = now();
    cuts.insertDueFor(
        requestId, sosId, side.name(), billedId, now.plus(FIRST_RETRY), now, reason.name(), amount);
    AfterCommit.run(() -> processNow(sosId));
  }

  /** The fast path: one attempt at each DUE cut of this job, off the caller's thread. */
  void processNow(UUID sosId) {
    Thread.startVirtualThread(
        () -> {
          try {
            for (BillingTokenCut row : cuts.findDueBySosId(sosId)) {
              attempt(row);
            }
          } catch (RuntimeException e) {
            // The row stays DUE; the sweep picks it up.
            log.warn("Token cut fast path for SOS {} failed: {}", sosId, e.toString());
          }
        });
  }

  /** Retries DUE cuts. One pod at a time; never inside a transaction. */
  @Scheduled(fixedDelayString = "${sos.billing.cut-sweep.interval-ms}")
  // No lockAtLeastFor: ShedLock rejects one longer than lockAtMostFor, so an interval set above
  // 10 minutes would break the sweep. Two pods running it back to back is harmless (state guards,
  // same request id).
  @SchedulerLock(name = "billingTokenCutSweep", lockAtMostFor = "PT10M")
  public void sweep() {
    if (!sweepEnabled || cuts == null) {
      return;
    }
    for (BillingTokenCut row : cuts.findDue(now(), SWEEP_BATCH)) {
      try {
        // Billing or Medusa down answers the same for every row: stop and wait for the next run.
        if (attempt(row) != Outcome.DONE) {
          return;
        }
      } catch (RuntimeException e) {
        log.error("Token cut {} failed in the sweep: {}", row.getRequestId(), e.toString());
      }
    }
  }

  /** One attempt at a ledger row; every state change is guarded by state = 'DUE'. */
  Outcome attempt(BillingTokenCut row) {
    LocalDateTime now = now();
    String id = row.getRequestId();
    if (row.getCreatedAt().plus(maxAge).isBefore(now)) {
      cuts.finish(id, State.GAVE_UP.name(), 0, now, "not cut within " + maxAge);
      log.error("Token cut {} gave up after {} attempts", id, row.getAttempts());
      count(State.GAVE_UP.name());
      return Outcome.DONE;
    }
    Optional<Boolean> billing = activation.billingState();
    if (billing.isEmpty()) {
      cuts.reschedule(id, 0, now.plus(DEFER), "billing state unknown");
      log.warn("Token cut {} deferred: billing state unknown", id);
      count("DEFERRED");
      return Outcome.DEFERRED;
    }
    if (!billing.get()) {
      cuts.finish(id, State.SKIPPED.name(), 0, now, null);
      count(State.SKIPPED.name());
      return Outcome.DONE;
    }
    String role =
        row.getSide() == Side.CUSTOMER
            ? customerRole(row.getBilledId())
            : mechanicRole(row.getBilledId());
    try {
      var cut = client.consume(row.getBilledId(), id, role, amountOf(row));
      cuts.finish(id, State.CUT.name(), 1, now, null);
      meters
          .counter("sos.billing.consume", "replayed", String.valueOf(cut.alreadyProcessed()))
          .increment();
      count(State.CUT.name());
      return Outcome.DONE;
    } catch (PlanRequiredException e) {
      cuts.finish(id, State.REFUSED.name(), 1, now, e.reason().name());
      log.warn("Token not cut for {}: {}", id, e.reason());
      meters.counter("sos.billing.consume.failed", "reason", e.reason().name()).increment();
      count(State.REFUSED.name());
      return Outcome.DONE;
    } catch (RuntimeException e) {
      int attempts = row.getAttempts() + 1;
      // Class name only: an error message from a remote service may carry account details.
      cuts.reschedule(id, 1, now.plus(backoff(attempts)), e.getClass().getSimpleName());
      log.warn("Token cut {} failed, attempt {}; retrying later", id, attempts);
      count("RETRY");
      return Outcome.RETRY;
    }
  }

  /** 1, 2, 4 … minutes after the n-th failed attempt, at most {@link #MAX_BACKOFF}. */
  static Duration backoff(int attempts) {
    int exp = Math.min(Math.max(attempts - 1, 0), 6);
    Duration d = Duration.ofMinutes(1L << exp);
    return d.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : d;
  }

  // The configured amount is only for a row an old pod wrote without one.
  private int amountOf(BillingTokenCut row) {
    if (row.getAmount() != null) {
      return row.getAmount();
    }
    return switch (row.getReason()) {
      case COMPLETED -> amounts.getCompleted();
      case CANCELLED -> amounts.getCancelled();
      case RELEASED -> amounts.getReleased();
    };
  }

  static String requestId(UUID sosId, Side side) {
    return sosId + (side == Side.CUSTOMER ? ":customer" : ":mechanic");
  }

  private static String cancelId(UUID sosId) {
    return sosId + ":customer:cancel";
  }

  private static String releaseId(UUID sosId, UUID mechanicId) {
    return sosId + ":mr:" + mechanicId;
  }

  private void count(String result) {
    meters.counter("sos.billing.cut", "result", result).increment();
  }

  // A gauge is read on every scrape: a failed count shows as no value rather than an error.
  private double safeCount(LongSupplier count) {
    try {
      return count.getAsLong();
    } catch (RuntimeException e) {
      return Double.NaN;
    }
  }

  private LocalDateTime now() {
    return LocalDateTime.now(clock);
  }

  private String customerRole(UUID userId) {
    return userRepository.findById(userId).map(User::getRole).orElse(DEFAULT_CUSTOMER_ROLE);
  }

  private String mechanicRole(UUID mechanicId) {
    return mechanicRepository
        .findById(mechanicId)
        .map(Mechanic::getRole)
        .orElse(DEFAULT_MECHANIC_ROLE);
  }

  // --- Old path (ledger off) -------------------------------------------------------------------

  /** Fire and forget; call after the completing transaction has committed. */
  public void consumeAsync(UUID sosId, UUID userId, UUID mechanicId) {
    Thread.startVirtualThread(
        () -> {
          if (!activation.isBillingActive()) {
            return;
          }
          Thread.startVirtualThread(() -> consumeCustomer(sosId, userId, 1000L));
          Thread.startVirtualThread(() -> consumeMechanic(sosId, mechanicId, 1000L));
        });
  }

  void consumeCustomer(UUID sosId, UUID userId, long backoffMs) {
    cut(requestId(sosId, Side.CUSTOMER), userId, customerRole(userId), backoffMs);
  }

  void consumeMechanic(UUID sosId, UUID mechanicId, long backoffMs) {
    cut(requestId(sosId, Side.MECHANIC), mechanicId, mechanicRole(mechanicId), backoffMs);
  }

  private void cut(String requestId, UUID billedId, String role, long backoffMs) {
    for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
      try {
        var cut = client.consume(billedId, requestId, role, amounts.getCompleted());
        meters
            .counter("sos.billing.consume", "replayed", String.valueOf(cut.alreadyProcessed()))
            .increment();
        return;
      } catch (PlanRequiredException e) {
        // Billing answered for good (no plan, expired, no tokens); asking again changes nothing.
        log.warn("Token not cut for {}: {}", requestId, e.reason());
        meters.counter("sos.billing.consume.failed", "reason", e.reason().name()).increment();
        return;
      } catch (RuntimeException e) {
        log.warn("Token cut for {} failed, attempt {}/{}", requestId, attempt, ATTEMPTS);
        if (attempt < ATTEMPTS && !sleep(backoffMs * attempt)) {
          break;
        }
      }
    }
    log.error("Token never cut for {} after {} attempts", requestId, ATTEMPTS);
    meters.counter("sos.billing.consume.failed", "reason", "UNAVAILABLE").increment();
  }

  private static boolean sleep(long ms) {
    try {
      Thread.sleep(ms);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
