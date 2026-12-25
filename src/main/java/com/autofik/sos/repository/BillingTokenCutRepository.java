package com.autofik.sos.repository;

import com.autofik.sos.domain.entity.BillingTokenCut;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * The billing token ledger. Every state change is guarded by {@code state = 'DUE'}, so when the
 * fast path and the sweep both reach a row the first answer wins and the second changes nothing.
 */
@Repository
public interface BillingTokenCutRepository extends JpaRepository<BillingTokenCut, String> {

  /** Records a cut as owed. Joins the caller's transaction; a second insert is a no-op. */
  @Transactional
  @Modifying
  @Query(
      value =
          "INSERT INTO billing_token_cut (request_id, sos_id, side, billed_id, state, attempts,"
              + " next_attempt_at, created_at, amount) "
              + "VALUES (:requestId, :sosId, :side, :billedId, 'DUE', 0, :nextAttemptAt,"
              + " :createdAt, :amount) "
              + "ON CONFLICT (request_id) DO NOTHING",
      nativeQuery = true)
  int insertDue(
      @Param("requestId") String requestId,
      @Param("sosId") UUID sosId,
      @Param("side") String side,
      @Param("billedId") UUID billedId,
      @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
      @Param("createdAt") LocalDateTime createdAt,
      @Param("amount") int amount);

  /** Like {@link #insertDue}, for a cancel or release: says why. */
  @Transactional
  @Modifying
  @Query(
      value =
          "INSERT INTO billing_token_cut (request_id, sos_id, side, billed_id, state, attempts,"
              + " next_attempt_at, created_at, reason, amount) "
              + "VALUES (:requestId, :sosId, :side, :billedId, 'DUE', 0, :nextAttemptAt,"
              + " :createdAt, :reason, :amount) "
              + "ON CONFLICT (request_id) DO NOTHING",
      nativeQuery = true)
  int insertDueFor(
      @Param("requestId") String requestId,
      @Param("sosId") UUID sosId,
      @Param("side") String side,
      @Param("billedId") UUID billedId,
      @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
      @Param("createdAt") LocalDateTime createdAt,
      @Param("reason") String reason,
      @Param("amount") int amount);

  @Query(
      value =
          "SELECT * FROM billing_token_cut WHERE state = 'DUE' AND next_attempt_at <= :now "
              + "ORDER BY next_attempt_at LIMIT :limit",
      nativeQuery = true)
  List<BillingTokenCut> findDue(@Param("now") LocalDateTime now, @Param("limit") int limit);

  @Query(
      value = "SELECT * FROM billing_token_cut WHERE sos_id = :sosId AND state = 'DUE'",
      nativeQuery = true)
  List<BillingTokenCut> findDueBySosId(@Param("sosId") UUID sosId);

  /** Ends a DUE row; {@code attemptDelta} is 1 when Billing was called for this answer. */
  @Transactional
  @Modifying
  @Query(
      value =
          "UPDATE billing_token_cut SET state = :state, attempts = attempts + :attemptDelta,"
              + " done_at = :now, last_error = :error "
              + "WHERE request_id = :requestId AND state = 'DUE'",
      nativeQuery = true)
  int finish(
      @Param("requestId") String requestId,
      @Param("state") String state,
      @Param("attemptDelta") int attemptDelta,
      @Param("now") LocalDateTime now,
      @Param("error") String error);

  /** Keeps a row DUE and moves its next attempt. */
  @Transactional
  @Modifying
  @Query(
      value =
          "UPDATE billing_token_cut SET attempts = attempts + :attemptDelta,"
              + " next_attempt_at = :next, last_error = :error "
              + "WHERE request_id = :requestId AND state = 'DUE'",
      nativeQuery = true)
  int reschedule(
      @Param("requestId") String requestId,
      @Param("attemptDelta") int attemptDelta,
      @Param("next") LocalDateTime next,
      @Param("error") String error);

  long countByState(BillingTokenCut.State state);

  @Query(
      value = "SELECT count(*) FROM billing_token_cut WHERE state = 'DUE' AND created_at < :before",
      nativeQuery = true)
  long countDueCreatedBefore(@Param("before") LocalDateTime before);
}
