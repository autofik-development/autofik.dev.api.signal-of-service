package com.autofik.sos.repository;

import com.autofik.sos.domain.entity.BidSos;
import com.autofik.sos.domain.enums.BidStatus;
import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.repository.projection.MechanicJobStats;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository // Tells Spring that this interface handles database operations and should be manageable
// by Spring's Dependency Injection
public interface BidSosRepository extends JpaRepository<BidSos, UUID> {
  // Note: By extending JpaRepository<BidSos, UUID>, methods like .save(), .findById(), and
  // .deleteById() are instantly available.

  /**
   * Finds all bids made for a specific emergency SOS request. SQL Equivalent behind the scenes:
   * SELECT * FROM bid_sos WHERE sos_id = ?
   *
   * <p>The bid response carries the bidder, rating included. Without this graph every bid cost one
   * more SELECT to load its mechanic (and the rating with it): twelve statements for ten bids, on
   * the screen the customer refreshes during the bidding window. The graph makes it one join.
   */
  @EntityGraph(attributePaths = {"mechanic", "mechanic.rate"})
  List<BidSos> findBySosRequestSosId(UUID sosId);

  /**
   * Completed jobs per mechanic for a whole bid list in one query, so the customer's bid cards cost
   * a constant number of statements however many mechanics bid. Mechanics with none are absent.
   */
  @Query(
      """
      SELECT new com.autofik.sos.repository.projection.MechanicJobCount(
        b.mechanic.mechanicId, COUNT(b))
      FROM BidSos b
      JOIN b.sosRequest s
      WHERE b.mechanic.mechanicId IN :mechanicIds
        AND b.status = com.autofik.sos.domain.enums.BidStatus.ACCEPTED
        AND s.status = com.autofik.sos.domain.enums.SosStatus.COMPLETED
      GROUP BY b.mechanic.mechanicId
      """)
  List<com.autofik.sos.repository.projection.MechanicJobCount> countCompletedJobs(
      @Param("mechanicIds") Collection<UUID> mechanicIds);

  /**
   * Finds all bids submitted by a specific mechanic. SQL Equivalent: SELECT * FROM bid_sos WHERE
   * mechanic_id = ?
   */
  List<BidSos> findByMechanicMechanicId(UUID mechanicId);

  Page<BidSos> findByMechanicMechanicId(UUID mechanicId, Pageable pageable);

  /**
   * Finds a list of bids for a specific SOS request filtered by their status (e.g., all PENDING
   * bids). SQL Equivalent: SELECT * FROM bid_sos WHERE sos_id = ? AND status = ?
   */
  List<BidSos> findBySosRequestSosIdAndStatus(UUID sosId, BidStatus status);

  /**
   * The bid's status as stored right now. A scalar query always reads the row, never the entity
   * already loaded in this transaction, so it is how a caller that just took the ticket lock sees
   * what another transaction committed while it waited.
   */
  @org.springframework.data.jpa.repository.Query(
      "SELECT b.status FROM BidSos b WHERE b.bidId = :bidId")
  Optional<BidStatus> currentStatus(
      @org.springframework.data.repository.query.Param("bidId") UUID bidId);

  /**
   * At most one ACCEPTED bid per SOS request — used to resolve the assigned mechanic. * Grabs only
   * the first matching bid record instead of a list. Uses 'Optional' because an ACCEPTED bid might
   * not exist yet if the customer is still picking a mechanic.
   */
  Optional<BidSos> findFirstBySosRequestSosIdAndStatus(UUID sosId, BidStatus status);

  /**
   * The bids in one status across many tickets, mechanic and its rating loaded: one query for a
   * whole page.
   */
  @Query(
      "select b from BidSos b join fetch b.mechanic m left join fetch m.rate"
          + " where b.sosRequest.sosId in :sosIds and b.status = :status")
  List<BidSos> findWithMechanicBySosIdsAndStatus(
      @Param("sosIds") Collection<UUID> sosIds, @Param("status") BidStatus status);

  /**
   * SOS statuses in which an ACCEPTED bid still means "this mechanic is on that job". A bid stays
   * ACCEPTED after the ticket is completed or cancelled, so the bid status alone says nothing about
   * whether the job is live.
   */
  List<SosStatus> ACTIVE_JOB_STATUSES =
      List.of(SosStatus.ACCEPTED, SosStatus.ON_THE_WAY, SosStatus.ARRIVED, SosStatus.IN_PROGRESS);

  Optional<BidSos>
      findFirstByMechanicMechanicIdAndStatusAndSosRequestStatusInOrderByRespondedAtDesc(
          UUID mechanicId, BidStatus status, Collection<SosStatus> sosStatuses);

  /**
   * The SOS a mechanic is working right now, used to route location broadcasts: the most recently
   * accepted bid whose ticket is still live. Finished jobs are ignored, so a mechanic's second job
   * is never mistaken for the first.
   */
  default Optional<BidSos> findActiveJob(UUID mechanicId) {
    return findFirstByMechanicMechanicIdAndStatusAndSosRequestStatusInOrderByRespondedAtDesc(
        mechanicId, BidStatus.ACCEPTED, ACTIVE_JOB_STATUSES);
  }

  @Query(
      "select count(b) > 0 from BidSos b where b.mechanic.mechanicId = :mechanicId"
          + " and b.sosRequest.sosId = :sosId and b.status = :bidStatus"
          + " and b.sosRequest.status in :sosStatuses")
  boolean existsAssignment(
      @Param("mechanicId") UUID mechanicId,
      @Param("sosId") UUID sosId,
      @Param("bidStatus") BidStatus bidStatus,
      @Param("sosStatuses") Collection<SosStatus> sosStatuses);

  /** The accepted bid of every job that is not finished: who is on which ticket right now. */
  @Query(
      "select b from BidSos b join fetch b.mechanic join fetch b.sosRequest s"
          + " where b.status = com.autofik.sos.domain.enums.BidStatus.ACCEPTED"
          + " and s.status in :sosStatuses")
  List<BidSos> findAcceptedOnJobs(@Param("sosStatuses") Collection<SosStatus> sosStatuses);

  /** Jobs a mechanic can still walk away from: accepted but not yet ARRIVED. */
  default List<BidSos> findAcceptedBeforeArrival() {
    return findAcceptedOnJobs(List.of(SosStatus.ACCEPTED, SosStatus.ON_THE_WAY));
  }

  /** True when the mechanic holds the accepted bid on this SOS and the ticket is still live. */
  default boolean isAssignedToActiveJob(UUID mechanicId, UUID sosId) {
    return existsAssignment(mechanicId, sosId, BidStatus.ACCEPTED, ACTIVE_JOB_STATUSES);
  }

  @Query(
      "select count(b) > 0 from BidSos b where b.mechanic.mechanicId = :mechanicId"
          + " and b.sosRequest.user.userId = :userId and b.status = :bidStatus"
          + " and b.sosRequest.status in :sosStatuses")
  boolean existsJobWithUser(
      @Param("mechanicId") UUID mechanicId,
      @Param("userId") UUID userId,
      @Param("bidStatus") BidStatus bidStatus,
      @Param("sosStatuses") Collection<SosStatus> sosStatuses);

  /** True when this driver has a live ticket that the mechanic has been accepted for. */
  default boolean isOnActiveJobWithDriver(UUID mechanicId, UUID userId) {
    return existsJobWithUser(mechanicId, userId, BidStatus.ACCEPTED, ACTIVE_JOB_STATUSES);
  }

  /**
   * Checks if a mechanic has already submitted a bid for a specific SOS request. Returns true or
   * false. This prevents a mechanic from sending duplicate bids for the same job. SQL Equivalent:
   * SELECT COUNT(*) > 0 FROM bid_sos WHERE sos_id = ? AND mechanic_id = ?
   */
  boolean existsBySosRequestSosIdAndMechanicMechanicId(UUID sosId, UUID mechanicId);

  /** The mechanic's bid on this SOS, if any (the latest, should history ever hold two). */
  Optional<BidSos> findFirstBySosRequestSosIdAndMechanicMechanicIdOrderByBidAtDesc(
      UUID sosId, UUID mechanicId);

  /**
   * Checks whether any bid at all exists for a SOS request, regardless of status or mechanic — used
   * to tell a true zero-response expiry from one where bids just weren't accepted in time.
   */
  boolean existsBySosRequestSosId(UUID sosId);

  /** True when the mechanic has a bid on this SOS in one of the given statuses. */
  boolean existsBySosRequestSosIdAndMechanicMechanicIdAndStatusIn(
      UUID sosId, UUID mechanicId, Collection<BidStatus> statuses);

  /** Drops every bid on the SOS in the given status; the caller must be in a transaction. */
  void deleteBySosRequestSosIdAndStatus(UUID sosId, BidStatus status);

  /**
   * Single-pass earnings and completed-job rollup for the mechanic summary. Uses {@code
   * jobCompletedAt} with {@code updatedAt} fallback for legacy completed rows.
   */
  @Query(
      """
      SELECT new com.autofik.sos.repository.projection.MechanicJobStats(
        SUM(CASE WHEN COALESCE(s.jobCompletedAt, s.updatedAt) >= :todayStart
                  AND COALESCE(s.jobCompletedAt, s.updatedAt) < :tomorrowStart
                 THEN b.price END),
        SUM(CASE WHEN COALESCE(s.jobCompletedAt, s.updatedAt) >= :yesterdayStart
                  AND COALESCE(s.jobCompletedAt, s.updatedAt) < :todayStart
                 THEN b.price END),
        SUM(b.price),
        COUNT(CASE WHEN COALESCE(s.jobCompletedAt, s.updatedAt) >= :todayStart
                    AND COALESCE(s.jobCompletedAt, s.updatedAt) < :tomorrowStart
                   THEN 1 END),
        COUNT(b)
      )
      FROM BidSos b
      JOIN b.sosRequest s
      WHERE b.mechanic.mechanicId = :mechanicId
        AND b.status = com.autofik.sos.domain.enums.BidStatus.ACCEPTED
        AND s.status = com.autofik.sos.domain.enums.SosStatus.COMPLETED
      """)
  MechanicJobStats aggregateCompletedJobs(
      @Param("mechanicId") UUID mechanicId,
      @Param("todayStart") LocalDateTime todayStart,
      @Param("tomorrowStart") LocalDateTime tomorrowStart,
      @Param("yesterdayStart") LocalDateTime yesterdayStart);

  /**
   * Jobs (accepted bids) of the mechanic for the summary job list, newest first; optional SOS
   * status filter, SosRequest fetched in one join.
   */
  @Query(
      value =
          """
          SELECT b FROM BidSos b
          JOIN FETCH b.sosRequest s
          WHERE b.mechanic.mechanicId = :mechanicId
            AND b.status = com.autofik.sos.domain.enums.BidStatus.ACCEPTED
            AND (:status IS NULL OR s.status = :status)
          ORDER BY COALESCE(s.jobCompletedAt, s.updatedAt) DESC
          """,
      countQuery =
          """
          SELECT COUNT(b) FROM BidSos b
          WHERE b.mechanic.mechanicId = :mechanicId
            AND b.status = com.autofik.sos.domain.enums.BidStatus.ACCEPTED
            AND (:status IS NULL OR b.sosRequest.status = :status)
          """)
  Page<BidSos> findJobsByMechanic(
      @Param("mechanicId") UUID mechanicId,
      @Param("status") com.autofik.sos.domain.enums.SosStatus status,
      Pageable pageable);

  /** Active jobs with SosRequest fetched so summary status lookup costs one query. */
  @Query(
      """
      SELECT b FROM BidSos b
      JOIN FETCH b.sosRequest s
      WHERE b.mechanic.mechanicId = :mechanicId
        AND b.status = com.autofik.sos.domain.enums.BidStatus.ACCEPTED
        AND s.status IN :sosStatuses
      ORDER BY b.respondedAt DESC
      """)
  List<BidSos> findActiveJobsWithSos(
      @Param("mechanicId") UUID mechanicId,
      @Param("sosStatuses") Collection<SosStatus> sosStatuses,
      Pageable pageable);
}
