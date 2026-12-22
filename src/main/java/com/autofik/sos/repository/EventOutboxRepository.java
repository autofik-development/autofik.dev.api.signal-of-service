package com.autofik.sos.repository;

import com.autofik.sos.domain.entity.EventOutbox;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** The Kafka outbox. A row moves once: pending, then sent or dead; never back. */
@Repository
public interface EventOutboxRepository extends JpaRepository<EventOutbox, Long> {

  /** Joins the caller's transaction, so the row commits or rolls back with the change. */
  @Transactional
  @Modifying
  @Query(
      value =
          "INSERT INTO event_outbox (event_id, topic, msg_key, payload, created_at, attempts) "
              + "VALUES (:eventId, :topic, :msgKey, :payload, :createdAt, 0)",
      nativeQuery = true)
  int insert(
      @Param("eventId") UUID eventId,
      @Param("topic") String topic,
      @Param("msgKey") String msgKey,
      @Param("payload") String payload,
      @Param("createdAt") LocalDateTime createdAt);

  @Query(
      value =
          "SELECT * FROM event_outbox WHERE sent_at IS NULL AND dead_at IS NULL "
              + "ORDER BY id LIMIT :limit",
      nativeQuery = true)
  List<EventOutbox> findPending(@Param("limit") int limit);

  @Transactional
  @Modifying
  @Query(
      value =
          "UPDATE event_outbox SET sent_at = :now, attempts = attempts + 1 "
              + "WHERE id = :id AND sent_at IS NULL",
      nativeQuery = true)
  int markSent(@Param("id") long id, @Param("now") LocalDateTime now);

  @Transactional
  @Modifying
  @Query(
      value =
          "UPDATE event_outbox SET dead_at = :now, attempts = attempts + 1, last_error = :error "
              + "WHERE id = :id AND sent_at IS NULL AND dead_at IS NULL",
      nativeQuery = true)
  int markDead(@Param("id") long id, @Param("now") LocalDateTime now, @Param("error") String error);

  @Transactional
  @Modifying
  @Query(
      value =
          "UPDATE event_outbox SET attempts = attempts + 1, last_error = :error "
              + "WHERE id = :id AND sent_at IS NULL",
      nativeQuery = true)
  int recordFailure(@Param("id") long id, @Param("error") String error);

  @Query(
      value = "SELECT count(*) FROM event_outbox WHERE sent_at IS NULL AND dead_at IS NULL",
      nativeQuery = true)
  long countPending();

  /** Seconds since the oldest pending row was written; no row when nothing is pending. */
  @Query(
      value =
          "SELECT EXTRACT(EPOCH FROM (CAST(:now AS timestamp) - created_at)) FROM event_outbox "
              + "WHERE sent_at IS NULL AND dead_at IS NULL ORDER BY id LIMIT 1",
      nativeQuery = true)
  List<Number> oldestPendingAgeSeconds(@Param("now") LocalDateTime now);

  @Transactional
  @Modifying
  @Query(
      value =
          "DELETE FROM event_outbox WHERE id IN "
              + "(SELECT id FROM event_outbox WHERE sent_at < :before LIMIT :limit)",
      nativeQuery = true)
  int deleteSentBefore(@Param("before") LocalDateTime before, @Param("limit") int limit);

  @Transactional
  @Modifying
  @Query(
      value =
          "DELETE FROM event_outbox WHERE id IN "
              + "(SELECT id FROM event_outbox WHERE dead_at < :before LIMIT :limit)",
      nativeQuery = true)
  int deleteDeadBefore(@Param("before") LocalDateTime before, @Param("limit") int limit);
}
