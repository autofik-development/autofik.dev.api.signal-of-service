package com.autofik.sos.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.autofik.sos.config.KafkaConfig;
import com.autofik.sos.dto.event.BidAcceptedEvent;
import com.autofik.sos.dto.event.BidCancelledEvent;
import com.autofik.sos.dto.event.BidCreatedEvent;
import com.autofik.sos.dto.event.BidRejectedEvent;
import com.autofik.sos.dto.event.MechanicLocationEvent;
import com.autofik.sos.dto.event.OneSignalPushFailedEvent;
import com.autofik.sos.dto.event.SosCreatedEvent;
import com.autofik.sos.dto.event.SosMediaUploadedEvent;
import com.autofik.sos.dto.event.SosNotificationEvent;
import com.autofik.sos.dto.event.SosStatusUpdatedEvent;
import com.autofik.sos.kafka.producer.EventOutboxWriter;
import com.autofik.sos.kafka.producer.SosEventProducer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

/**
 * Topic routing and keys. The key decides the partition, and per-SOS ordering only holds while
 * every event for one SOS carries the same key, so a wrong key here is a silent ordering bug.
 */
@ExtendWith(MockitoExtension.class)
class SosEventProducerTest {

  @Mock KafkaTemplate<String, Object> kafkaTemplate;

  @org.mockito.Spy
  io.micrometer.core.instrument.simple.SimpleMeterRegistry meters =
      new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

  @InjectMocks SosEventProducer producer;

  private final UUID sosId = UUID.randomUUID();
  private final UUID other = UUID.randomUUID();

  /** A record for this topic, key and value, carrying a UUID eventId header. */
  private static ProducerRecord<String, Object> record(String topic, String key, Object value) {
    return argThat(
        r ->
            r.topic().equals(topic)
                && Objects.equals(r.key(), key)
                && r.value() == value
                && eventId(r) != null);
  }

  private static UUID eventId(ProducerRecord<String, Object> r) {
    Header h = r.headers().lastHeader(SosEventProducer.EVENT_ID_HEADER);
    return h == null ? null : UUID.fromString(new String(h.value(), StandardCharsets.UTF_8));
  }

  // ── outbox routing ──────────────────────────────────────────────────────────

  private SosEventProducer withOutbox(EventOutboxWriter writer) {
    SosEventProducer p = new SosEventProducer(kafkaTemplate, meters, writer);
    ReflectionTestUtils.setField(p, "outboxWriteEnabled", true);
    return p;
  }

  @Test
  void outboxOn_domainEventsAreWrittenToTheOutbox_notSentDirectly() {
    EventOutboxWriter writer = mock(EventOutboxWriter.class);
    SosEventProducer p = withOutbox(writer);
    SosStatusUpdatedEvent status =
        new SosStatusUpdatedEvent(sosId, other, other, null, null, LocalDateTime.now());
    SosNotificationEvent fanOut =
        new SosNotificationEvent("SOS_CREATED", null, "MECHANIC", sosId, "t", "b");

    p.publishStatusUpdated(status);
    p.publishNotification(fanOut);

    verify(writer).write(KafkaConfig.TOPIC_SOS_STATUS_UPDATED, sosId.toString(), status);
    verify(writer).write(KafkaConfig.TOPIC_SOS_NOTIFICATION, null, fanOut);
    verifyNoInteractions(kafkaTemplate);
    assertThat(meters.counter("sos.events.published", "kind", "status_updated").count())
        .isEqualTo(1);
  }

  @Test
  void outboxOn_gpsAndPushFailures_stillGoDirect() {
    EventOutboxWriter writer = mock(EventOutboxWriter.class);
    SosEventProducer p = withOutbox(writer);
    MechanicLocationEvent location =
        new MechanicLocationEvent(
            sosId, other, 11.5, 104.9, OffsetDateTime.now(), null, null, null, null);
    OneSignalPushFailedEvent failed =
        new OneSignalPushFailedEvent(other, 500, "boom", LocalDateTime.now());

    p.publishMechanicLocation(location);
    p.publishOneSignalPushFailed(failed);

    verifyNoInteractions(writer);
    verify(kafkaTemplate)
        .send(record(KafkaConfig.TOPIC_MECHANIC_LOCATION_UPDATED, sosId.toString(), location));
    verify(kafkaTemplate).send(record(KafkaConfig.TOPIC_SOS_DLQ, other.toString(), failed));
  }

  @Test
  void outboxOn_inATransaction_writesNow_butCountsOnlyAfterCommit() {
    EventOutboxWriter writer = mock(EventOutboxWriter.class);
    SosEventProducer p = withOutbox(writer);
    BidCancelledEvent cancelled = new BidCancelledEvent(other, sosId, other, LocalDateTime.now());
    TransactionSynchronizationManager.initSynchronization();
    try {
      p.publishBidCancelled(cancelled);

      verify(writer).write(KafkaConfig.TOPIC_SOS_BID_CANCELLED, sosId.toString(), cancelled);
      assertThat(meters.find("sos.events.published").counter()).isNull();

      TransactionSynchronizationUtils.triggerAfterCommit();
      assertThat(meters.counter("sos.events.published", "kind", "bid_cancelled").count())
          .isEqualTo(1);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void everySend_getsItsOwnEventId() {
    SosStatusUpdatedEvent status =
        new SosStatusUpdatedEvent(sosId, other, other, null, null, LocalDateTime.now());
    producer.publishStatusUpdated(status);
    producer.publishStatusUpdated(status);
    producer.publishStatusUpdated(status);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<ProducerRecord<String, Object>> sent =
        ArgumentCaptor.forClass(ProducerRecord.class);
    verify(kafkaTemplate, times(3)).send(sent.capture());
    Set<UUID> ids = new HashSet<>();
    sent.getAllValues().forEach(r -> ids.add(eventId(r)));
    assertThat(ids).hasSize(3).doesNotContainNull();
  }

  @Test
  void sosCreated_goesToSosCreated_keyedBySosId() {
    SosCreatedEvent e =
        new SosCreatedEvent(
            sosId, other, other.toString(), "TOW", "d", 11.5, 104.9, null, LocalDateTime.now());
    producer.publishSosCreated(e);
    verify(kafkaTemplate).send(record(KafkaConfig.TOPIC_SOS_CREATED, sosId.toString(), e));
  }

  @Test
  void bidEvents_goToTheirOwnTopics_allKeyedBySosId() {
    BidCreatedEvent created =
        new BidCreatedEvent(other, sosId, other, null, null, null, null, null, LocalDateTime.now());
    BidAcceptedEvent accepted =
        new BidAcceptedEvent(other, sosId, other, other, 11.5, 104.9, LocalDateTime.now());
    BidRejectedEvent rejected = new BidRejectedEvent(sosId, List.of(other));
    BidCancelledEvent cancelled = new BidCancelledEvent(other, sosId, other, LocalDateTime.now());

    producer.publishBidCreated(created);
    producer.publishBidAccepted(accepted);
    producer.publishBidRejected(rejected);
    producer.publishBidCancelled(cancelled);

    verify(kafkaTemplate)
        .send(record(KafkaConfig.TOPIC_SOS_BID_CREATED, sosId.toString(), created));
    verify(kafkaTemplate)
        .send(record(KafkaConfig.TOPIC_SOS_BID_ACCEPTED, sosId.toString(), accepted));
    verify(kafkaTemplate)
        .send(record(KafkaConfig.TOPIC_SOS_BID_REJECTED, sosId.toString(), rejected));
    verify(kafkaTemplate)
        .send(record(KafkaConfig.TOPIC_SOS_BID_CANCELLED, sosId.toString(), cancelled));
  }

  @Test
  void statusLocationAndMedia_areKeyedBySosId() {
    SosStatusUpdatedEvent status =
        new SosStatusUpdatedEvent(sosId, other, other, null, null, LocalDateTime.now());
    MechanicLocationEvent location =
        new MechanicLocationEvent(
            sosId, other, 11.5, 104.9, OffsetDateTime.now(), null, null, null, null);
    SosMediaUploadedEvent media =
        new SosMediaUploadedEvent(sosId, other, "USER", other, LocalDateTime.now());

    producer.publishStatusUpdated(status);
    producer.publishMechanicLocation(location);
    producer.publishMediaUploaded(media);

    verify(kafkaTemplate)
        .send(record(KafkaConfig.TOPIC_SOS_STATUS_UPDATED, sosId.toString(), status));
    verify(kafkaTemplate)
        .send(record(KafkaConfig.TOPIC_MECHANIC_LOCATION_UPDATED, sosId.toString(), location));
    verify(kafkaTemplate)
        .send(record(KafkaConfig.TOPIC_SOS_MEDIA_UPLOADED, sosId.toString(), media));
  }

  @Test
  void targetedNotification_isKeyedByRecipient() {
    SosNotificationEvent e =
        new SosNotificationEvent("BID_ACCEPTED", other, "USER", sosId, "t", "b");
    producer.publishNotification(e);
    verify(kafkaTemplate).send(record(KafkaConfig.TOPIC_SOS_NOTIFICATION, other.toString(), e));
  }

  @Test
  void fanOutNotification_withoutRecipient_hasNullKey_insteadOfThrowing() {
    SosNotificationEvent e =
        new SosNotificationEvent("SOS_CREATED", null, "MECHANIC", sosId, "t", "b");
    producer.publishNotification(e);
    verify(kafkaTemplate).send(record(KafkaConfig.TOPIC_SOS_NOTIFICATION, null, e));
  }

  @Test
  void pushFailure_goesToTheDeadLetterTopic_keyedByRecipient() {
    OneSignalPushFailedEvent e =
        new OneSignalPushFailedEvent(other, 500, "boom", LocalDateTime.now());
    producer.publishOneSignalPushFailed(e);
    verify(kafkaTemplate).send(record(KafkaConfig.TOPIC_SOS_DLQ, other.toString(), e));
  }

  @Test
  void everyPublish_isCounted_byKind_andStatusTransitionsByTargetStatus() {
    java.util.UUID id = java.util.UUID.randomUUID();
    producer.publishStatusUpdated(
        new com.autofik.sos.dto.event.SosStatusUpdatedEvent(
            id,
            null,
            id,
            com.autofik.sos.domain.enums.SosStatus.PENDING,
            com.autofik.sos.domain.enums.SosStatus.EXPIRED,
            java.time.LocalDateTime.now()));
    producer.publishNotification(
        new com.autofik.sos.dto.event.SosNotificationEvent(
            "SOS_AUTO_REBROADCAST", id, "USER", id, "t", "b"));

    assertThat(meters.counter("sos.events.published", "kind", "status_updated").count())
        .isEqualTo(1);
    assertThat(meters.counter("sos.status.transitions", "to", "EXPIRED").count()).isEqualTo(1);
    assertThat(meters.counter("sos.notifications", "type", "SOS_AUTO_REBROADCAST").count())
        .isEqualTo(1);
  }

  @Test
  void aFailedSend_isCountedByTopic_andDoesNotThrow() {
    java.util.UUID id = java.util.UUID.randomUUID();
    when(kafkaTemplate.send(ArgumentMatchers.<ProducerRecord<String, Object>>any()))
        .thenReturn(
            java.util.concurrent.CompletableFuture.failedFuture(
                new RuntimeException("broker down")));

    producer.publishBidCancelled(
        new com.autofik.sos.dto.event.BidCancelledEvent(id, id, id, java.time.LocalDateTime.now()));

    assertThat(meters.counter("sos.events.failed", "topic", "sos.bid.cancelled").count())
        .isEqualTo(1);
  }
}
