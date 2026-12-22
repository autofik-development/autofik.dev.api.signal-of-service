package com.autofik.sos.kafka.producer;

import com.autofik.sos.config.KafkaConfig;
import com.autofik.sos.repository.EventOutboxRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes one Kafka event to {@code event_outbox}. Inside the caller's transaction when one is
 * active, so the event commits or rolls back with the change; in its own short transaction when
 * there is none (the methods that publish after their commit) or when the caller's is read-only.
 *
 * <p>The payload is the JSON the producer's serializer would send, built with the same mapper, so
 * the relay puts the same bytes on the topic.
 */
@Component
public class EventOutboxWriter {

  private final EventOutboxRepository outbox;
  private final TransactionTemplate ownTransaction;
  private final MeterRegistry meters;
  private final ObjectMapper mapper = KafkaConfig.kafkaObjectMapper();

  public EventOutboxWriter(
      EventOutboxRepository outbox, PlatformTransactionManager txManager, MeterRegistry meters) {
    this.outbox = outbox;
    this.meters = meters;
    this.ownTransaction = new TransactionTemplate(txManager);
    this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * Records the event; the caller's transaction fails if this does.
   *
   * @return the event id the relay will send as the {@code eventId} header
   */
  public UUID write(String topic, String key, Object event) {
    UUID eventId = UUID.randomUUID();
    try {
      String payload = mapper.writeValueAsString(event);
      Runnable insert = () -> outbox.insert(eventId, topic, key, payload, LocalDateTime.now());
      if (TransactionSynchronizationManager.isActualTransactionActive()
          && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
        insert.run();
      } else {
        ownTransaction.executeWithoutResult(status -> insert.run());
      }
      return eventId;
    } catch (JsonProcessingException e) {
      meters.counter("sos.outbox.write.failed").increment();
      throw new IllegalArgumentException("Event cannot be written as JSON: " + topic, e);
    } catch (RuntimeException e) {
      meters.counter("sos.outbox.write.failed").increment();
      throw e;
    }
  }
}
