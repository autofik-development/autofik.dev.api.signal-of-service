package com.autofik.sos.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.autofik.sos.config.BillingConfig;
import com.autofik.sos.domain.entity.BillingTokenCut;
import com.autofik.sos.domain.entity.BillingTokenCut.Side;
import com.autofik.sos.domain.entity.BillingTokenCut.State;
import com.autofik.sos.domain.entity.User;
import com.autofik.sos.dto.external.BillingConsumeResponse;
import com.autofik.sos.dto.response.TokenCost;
import com.autofik.sos.exception.PlanRequiredException;
import com.autofik.sos.exception.ServiceUnavailableException;
import com.autofik.sos.repository.BillingTokenCutRepository;
import com.autofik.sos.repository.MechanicRepository;
import com.autofik.sos.repository.UserRepository;
import com.autofik.sos.service.BillingClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

/** The billing ledger path: what each attempt does to a row, and how the sweep walks them. */
class BillingTokenCutterLedgerTest {

  private static final ZoneId ZONE = ZoneId.of("Asia/Phnom_Penh");
  private static final Duration MAX_AGE = Duration.ofHours(6);

  private final BillingActivationService activation = mock(BillingActivationService.class);
  private final BillingClient client = mock(BillingClient.class);
  private final UserRepository users = mock(UserRepository.class);
  private final MechanicRepository mechanics = mock(MechanicRepository.class);
  private final BillingTokenCutRepository cuts = mock(BillingTokenCutRepository.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final BillingConfig config = new BillingConfig();
  private final Clock clock = Clock.fixed(Instant.parse("2026-12-20T03:00:00Z"), ZONE);
  private final LocalDateTime now = LocalDateTime.now(clock);
  private final UUID sosId = UUID.randomUUID();
  private final UUID userId = UUID.randomUUID();
  private final UUID mechanicId = UUID.randomUUID();
  private BillingTokenCutter cutter;

  @BeforeEach
  void setUp() {
    config.setEnabled(true);
    cutter = cutter(true, true);
    when(activation.billingState()).thenReturn(Optional.of(true));
    when(users.findById(userId))
        .thenReturn(Optional.of(User.builder().userId(userId).role("CUSTOMER").build()));
  }

  private BillingTokenCutter cutter(boolean ledger, boolean sweep) {
    return new BillingTokenCutter(
        activation,
        client,
        users,
        mechanics,
        meters,
        cuts,
        config,
        ledger,
        sweep,
        MAX_AGE,
        new BillingConfig.TokenAmounts(20, 15, 10),
        clock);
  }

  private BillingTokenCut row(int attempts, LocalDateTime createdAt) {
    return BillingTokenCut.builder()
        .requestId(sosId + ":customer")
        .sosId(sosId)
        .side(Side.CUSTOMER)
        .billedId(userId)
        .state(State.DUE)
        .attempts(attempts)
        .nextAttemptAt(now)
        .createdAt(createdAt)
        .amount(20)
        .build();
  }

  private static BillingConsumeResponse.Data cut(boolean replayed) {
    return new BillingConsumeResponse.Data("u", "b", "r", 1, 399, replayed);
  }

  private double counted(String result) {
    var c = meters.find("sos.billing.cut").tag("result", result).counter();
    return c == null ? 0 : c.count();
  }

  // ── onCompleted ────────────────────────────────────────────────────────────

  @Test
  void onCompleted_inTheTransaction_recordsBothCuts_andTriesThemOnlyAfterCommit() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      cutter.onCompleted(sosId, userId, mechanicId);

      LocalDateTime firstRetry = now.plus(BillingTokenCutter.FIRST_RETRY);
      verify(cuts).insertDue(sosId + ":customer", sosId, "CUSTOMER", userId, firstRetry, now, 20);
      verify(cuts)
          .insertDue(sosId + ":mechanic", sosId, "MECHANIC", mechanicId, firstRetry, now, 20);
      verifyNoInteractions(client, activation);
      verify(cuts, never()).findDueBySosId(any());

      TransactionSynchronizationUtils.triggerAfterCommit();
      verify(cuts, timeout(2_000)).findDueBySosId(sosId);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void onCompleted_billingDisabledInConfig_recordsNothing() {
    config.setEnabled(false);

    cutter.onCompleted(sosId, userId, mechanicId);

    verifyNoInteractions(cuts, client);
  }

  @Test
  void onCompleted_ledgerOff_writesNoRows() {
    cutter(false, false).onCompleted(sosId, userId, mechanicId);

    verify(cuts, never()).insertDue(anyString(), any(), anyString(), any(), any(), any(), anyInt());
  }

  // ── onCancelled / onReleased ───────────────────────────────────────────────

  @Test
  void onCancelled_recordsOneCustomerCut() {
    cutter.onCancelled(sosId, userId);

    verify(cuts)
        .insertDueFor(
            sosId + ":customer:cancel",
            sosId,
            "CUSTOMER",
            userId,
            now.plus(BillingTokenCutter.FIRST_RETRY),
            now,
            "CANCELLED",
            15);
  }

  @Test
  void onReleased_recordsOneMechanicCut_idCarriesTheMechanic() {
    cutter.onReleased(sosId, mechanicId);

    String id = sosId + ":mr:" + mechanicId;
    verify(cuts)
        .insertDueFor(
            id,
            sosId,
            "MECHANIC",
            mechanicId,
            now.plus(BillingTokenCutter.FIRST_RETRY),
            now,
            "RELEASED",
            10);
    // request_id is VARCHAR(80)
    org.junit.jupiter.api.Assertions.assertTrue(id.length() <= 80);
  }

  @Test
  void onCancelled_ledgerOffOrBillingOff_recordsNothing() {
    cutter(false, false).onCancelled(sosId, userId);
    config.setEnabled(false);
    cutter.onReleased(sosId, mechanicId);

    verifyNoInteractions(cuts, client);
  }

  // ── attempt ────────────────────────────────────────────────────────────────

  @Test
  void success_marksCut_withTheStoredRequestId() {
    when(client.consume(any(), any(), any(), anyInt())).thenReturn(cut(false));

    assertThat(cutter.attempt(row(0, now))).isEqualTo(BillingTokenCutter.Outcome.DONE);

    verify(client).consume(userId, sosId + ":customer", "CUSTOMER", 20);
    verify(cuts).finish(sosId + ":customer", "CUT", 1, now, null);
    assertThat(counted("CUT")).isEqualTo(1);
  }

  @Test
  void billing503_keepsItDue_withBackoff_andCountsARetry() {
    when(client.consume(any(), any(), any(), anyInt()))
        .thenThrow(new ServiceUnavailableException("503"));

    assertThat(cutter.attempt(row(2, now))).isEqualTo(BillingTokenCutter.Outcome.RETRY);

    // Third failed attempt: 4 minutes.
    verify(cuts)
        .reschedule(sosId + ":customer", 1, now.plusMinutes(4), "ServiceUnavailableException");
    verify(cuts, never()).finish(anyString(), anyString(), anyInt(), any(), any());
    assertThat(counted("RETRY")).isEqualTo(1);
  }

  /**
   * Billing cut the token but the answer never arrived (timeout): the next attempt sends the same
   * request id, billing answers "already processed", and the row ends CUT. Never a second token.
   */
  @Test
  void timeoutWithUnknownOutcome_thenRetry_sendsTheSameRequestId_andEndsCut() {
    when(client.consume(any(), any(), any(), anyInt()))
        .thenThrow(new ServiceUnavailableException("read timed out"))
        .thenReturn(cut(true));

    assertThat(cutter.attempt(row(0, now))).isEqualTo(BillingTokenCutter.Outcome.RETRY);
    assertThat(cutter.attempt(row(1, now))).isEqualTo(BillingTokenCutter.Outcome.DONE);

    verify(client, times(2)).consume(userId, sosId + ":customer", "CUSTOMER", 20);
    verify(cuts).finish(sosId + ":customer", "CUT", 1, now, null);
    assertThat(meters.counter("sos.billing.consume", "replayed", "true").count()).isEqualTo(1);
  }

  @Test
  void aRefusal_isFinal() {
    when(client.consume(any(), any(), any(), anyInt()))
        .thenThrow(new PlanRequiredException(PlanRequiredException.Reason.NO_TOKENS));

    assertThat(cutter.attempt(row(0, now))).isEqualTo(BillingTokenCutter.Outcome.DONE);

    verify(cuts).finish(sosId + ":customer", "REFUSED", 1, now, "NO_TOKENS");
  }

  @Test
  void unknownBillingState_staysDue_neverSkipped_andCallsNoBilling() {
    when(activation.billingState()).thenReturn(Optional.empty());

    assertThat(cutter.attempt(row(0, now))).isEqualTo(BillingTokenCutter.Outcome.DEFERRED);

    verify(cuts)
        .reschedule(
            sosId + ":customer", 0, now.plus(BillingTokenCutter.DEFER), "billing state unknown");
    verify(cuts, never()).finish(anyString(), anyString(), anyInt(), any(), any());
    verifyNoInteractions(client);
    assertThat(counted("DEFERRED")).isEqualTo(1);
  }

  @Test
  void billingInactive_isSkipped() {
    when(activation.billingState()).thenReturn(Optional.of(false));

    cutter.attempt(row(0, now));

    verify(cuts).finish(sosId + ":customer", "SKIPPED", 0, now, null);
    verifyNoInteractions(client);
  }

  @Test
  void olderThanTheGiveUpAge_givesUp_withoutCallingBilling_andCountsIt() {
    cutter.attempt(row(9, now.minus(MAX_AGE).minusSeconds(1)));

    verify(cuts).finish(eq(sosId + ":customer"), eq("GAVE_UP"), eq(0), eq(now), anyString());
    verifyNoInteractions(client);
    assertThat(counted("GAVE_UP")).isEqualTo(1);
  }

  @Test
  void backoff_doubles_upToAnHour() {
    assertThat(BillingTokenCutter.backoff(1)).isEqualTo(Duration.ofMinutes(1));
    assertThat(BillingTokenCutter.backoff(2)).isEqualTo(Duration.ofMinutes(2));
    assertThat(BillingTokenCutter.backoff(6)).isEqualTo(Duration.ofMinutes(32));
    assertThat(BillingTokenCutter.backoff(7)).isEqualTo(Duration.ofMinutes(60));
    assertThat(BillingTokenCutter.backoff(50)).isEqualTo(Duration.ofMinutes(60));
  }

  // ── sweep ──────────────────────────────────────────────────────────────────

  /** The fast path never ran (pod killed after the commit): the sweep cuts what is still DUE. */
  @Test
  void killedAfterCommit_theSweepCutsTheDueRows() {
    BillingTokenCut customer = row(0, now.minusMinutes(3));
    BillingTokenCut mechanic =
        BillingTokenCut.builder()
            .requestId(sosId + ":mechanic")
            .sosId(sosId)
            .side(Side.MECHANIC)
            .billedId(mechanicId)
            .state(State.DUE)
            .nextAttemptAt(now)
            .createdAt(now.minusMinutes(3))
            .amount(20)
            .build();
    when(cuts.findDue(now, BillingTokenCutter.SWEEP_BATCH)).thenReturn(List.of(customer, mechanic));
    when(client.consume(any(), any(), any(), anyInt())).thenReturn(cut(false));

    cutter.sweep();

    verify(client).consume(userId, sosId + ":customer", "CUSTOMER", 20);
    verify(client).consume(mechanicId, sosId + ":mechanic", "mechanic", 20);
    verify(cuts, times(2)).finish(anyString(), eq("CUT"), eq(1), eq(now), isNull());
  }

  @Test
  void sweep_stopsAtTheFirstUnavailable_insteadOfHammeringBilling() {
    when(cuts.findDue(now, BillingTokenCutter.SWEEP_BATCH))
        .thenReturn(List.of(row(0, now), row(0, now), row(0, now)));
    when(client.consume(any(), any(), any(), anyInt()))
        .thenThrow(new ServiceUnavailableException("down"));

    cutter.sweep();

    verify(client, times(1)).consume(any(), any(), any(), anyInt());
  }

  @Test
  void sweep_off_doesNothing() {
    cutter(true, false).sweep();

    verifyNoInteractions(cuts, client);
  }

  // ── tokensCharged ──────────────────────────────────────────────────────────

  private void ledgerHolds(BillingTokenCut... rows) {
    when(cuts.findAllById(any())).thenReturn(List.of(rows));
  }

  @Test
  void tokensCharged_countsOnlyTheCallersOwnRow() {
    BillingTokenCut mechanicRow = row(0, now);
    mechanicRow.setBilledId(mechanicId);
    mechanicRow.setAmount(15);
    ledgerHolds(row(0, now), mechanicRow);

    assertThat(cutter.tokensCharged(sosId, userId)).isEqualTo(20);
    assertThat(cutter.tokensCharged(sosId, mechanicId)).isEqualTo(15);
    assertThat(cutter.tokensCharged(sosId, UUID.randomUUID())).isNull();
  }

  @Test
  void tokensCharged_isZero_whenTheCutDidNotHappen() {
    for (State state : List.of(State.REFUSED, State.SKIPPED, State.GAVE_UP)) {
      BillingTokenCut row = row(1, now);
      row.setState(state);
      ledgerHolds(row);

      assertThat(cutter.tokensCharged(sosId, userId)).as(state.name()).isZero();
    }
  }

  @Test
  void tokensCharged_ledgerOff_isUnknown() {
    assertThat(cutter(false, false).tokensCharged(sosId, userId)).isNull();

    verifyNoInteractions(cuts);
  }

  @Test
  void tokensCharged_looksUpTheIdsTheCancelAndReleaseWrote() {
    cutter.onCancelled(sosId, userId);
    cutter.onReleased(sosId, mechanicId);
    cutter.tokensCharged(sosId, mechanicId);

    verify(cuts)
        .findAllById(
            List.of(
                sosId + ":customer",
                sosId + ":mechanic",
                sosId + ":customer:cancel",
                sosId + ":mr:" + mechanicId));
  }

  // ── tokenCost ──────────────────────────────────────────────────────────────

  @Test
  void tokenCost_quotesOnlyWhatWouldBeCharged() {
    assertThat(cutter.tokenCost(true, false)).isEqualTo(new TokenCost(15, null, 20));
    assertThat(cutter.tokenCost(false, true)).isEqualTo(new TokenCost(null, 10, 20));
    assertThat(cutter(false, false).tokenCost(true, true))
        .as("without the ledger only a completion is charged")
        .isEqualTo(new TokenCost(null, null, 20));

    config.setEnabled(false);
    assertThat(cutter.tokenCost(true, true)).isNull();
  }
}
