package com.autofik.sos.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.autofik.sos.config.KafkaConfig;
import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.dto.event.SosStatusUpdatedEvent;
import com.autofik.sos.kafka.producer.EventOutboxWriter;
import com.autofik.sos.repository.EventOutboxRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class EventOutboxWriterTest {

  private final EventOutboxRepository repo = mock(EventOutboxRepository.class);
  private final PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final EventOutboxWriter writer = new EventOutboxWriter(repo, tm, meters);
  private final UUID sosId = UUID.randomUUID();
  private final SosStatusUpdatedEvent event =
      new SosStatusUpdatedEvent(
          sosId,
          UUID.randomUUID(),
          UUID.randomUUID(),
          SosStatus.ACCEPTED,
          SosStatus.ON_THE_WAY,
          LocalDateTime.of(2026, 12, 20, 10, 0, 5));

  @AfterEach
  void clearTransactionState() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
    TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
  }

  @Test
  void inAnActiveTransaction_insertsThere_withoutOpeningItsOwn() {
    TransactionSynchronizationManager.setActualTransactionActive(true);

    UUID eventId = writer.write("sos.status.updated", sosId.toString(), event);

    verify(repo)
        .insert(eq(eventId), eq("sos.status.updated"), eq(sosId.toString()), anyString(), any());
    verifyNoInteractions(tm);
  }

  @Test
  void withNoTransaction_insertsInItsOwnShortOne() {
    when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

    writer.write("sos.status.updated", sosId.toString(), event);

    verify(tm)
        .getTransaction(
            argThat(
                d -> d.getPropagationBehavior() == TransactionDefinition.PROPAGATION_REQUIRES_NEW));
    verify(repo).insert(any(), any(), any(), anyString(), any());
  }

  @Test
  void inAReadOnlyTransaction_insertsInItsOwn() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
    when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

    writer.write("sos.status.updated", sosId.toString(), event);

    verify(tm).getTransaction(any());
  }

  /** The relay sends the stored text as bytes: they must be what the JSON serializer sends. */
  @Test
  void payload_isExactlyWhatTheKafkaSerializerWouldSend() {
    TransactionSynchronizationManager.setActualTransactionActive(true);

    writer.write("sos.status.updated", sosId.toString(), event);

    ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
    verify(repo).insert(any(), any(), any(), payload.capture(), any());
    try (JsonSerializer<Object> serializer =
        new JsonSerializer<>(KafkaConfig.kafkaObjectMapper())) {
      serializer.setAddTypeInfo(false);
      byte[] direct = serializer.serialize("sos.status.updated", event);
      assertThat(payload.getValue().getBytes(StandardCharsets.UTF_8)).isEqualTo(direct);
    }
    assertThat(payload.getValue()).contains("\"2026-12-20T10:00:05\"");
  }

  @Test
  void aFailedInsert_failsTheCaller_andIsCounted() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    when(repo.insert(any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("statement timeout"));

    assertThatThrownBy(() -> writer.write("sos.status.updated", sosId.toString(), event))
        .hasMessage("statement timeout");
    assertThat(meters.counter("sos.outbox.write.failed").count()).isEqualTo(1);
  }
}
