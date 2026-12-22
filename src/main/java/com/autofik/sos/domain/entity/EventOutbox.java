package com.autofik.sos.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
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
 * One Kafka event waiting to be sent, see V12__event_outbox.sql. Written and moved on by native
 * statements in {@code EventOutboxRepository}.
 */
@Entity
@Table(name = "event_outbox")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class EventOutbox {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id", updatable = false, nullable = false)
  private Long id;

  /** Sent as the record's {@code eventId} header; consumers drop a repeat by it. */
  @Column(name = "event_id", nullable = false, unique = true)
  private UUID eventId;

  @Column(name = "topic", length = 100, nullable = false)
  private String topic;

  @Column(name = "msg_key", length = 100)
  private String msgKey;

  @Column(name = "payload", nullable = false, columnDefinition = "TEXT")
  private String payload;

  @Column(name = "created_at", nullable = false)
  private LocalDateTime createdAt;

  @Column(name = "sent_at")
  private LocalDateTime sentAt;

  @Column(name = "dead_at")
  private LocalDateTime deadAt;

  @Column(name = "attempts", nullable = false)
  private int attempts;

  @Column(name = "last_error", length = 300)
  private String lastError;
}
