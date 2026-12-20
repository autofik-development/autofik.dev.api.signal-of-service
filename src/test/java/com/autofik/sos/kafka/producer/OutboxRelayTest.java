package com.autofik.sos.kafka.producer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.autofik.sos.domain.entity.EventOutbox;
import com.autofik.sos.repository.EventOutboxRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.kafka.core.KafkaProducerException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

class OutboxRelayTest {

  private final EventOutboxRepository repo = mock(EventOutboxRepository.class);

  @SuppressWarnings("unchecked")
  private final KafkaTemplate<String, byte[]> bytes = mock(KafkaTemplate.class);

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final AtomicLong clock = new AtomicLong(1_000_000_000L);
  private OutboxRelay relay;

  @BeforeEach
  void setUp() {
    relay = new OutboxRelay(repo, bytes, meters, true, 200, clock::get);
  }

  private static EventOutbox row(long id, String key) {
    return EventOutbox.builder()
        .id(id)
        .eventId(UUID.randomUUID())
        .topic("sos.status.updated")
        .msgKey(key)
        .payload("{\"n\":" + id + "}")
        .createdAt(LocalDateTime.now())
        .build();
  }

  private static CompletableFuture<SendResult<String, byte[]>> ok() {
    return CompletableFuture.completedFuture(null);
  }

  private static CompletableFuture<SendResult<String, byte[]>> failed(Throwable cause) {
    return CompletableFuture.failedFuture(
        new KafkaProducerException(new ProducerRecord<>("t", "k"), "send failed", cause));
  }

  @Test
  void sendsInIdOrder_withTheStoredKeyBytesAndEventId_thenMarksEachSent() {
    EventOutbox a = row(1, "sos-1");
    EventOutbox b = row(2, "sos-1");
    when(repo.findPending(OutboxRelay.BATCH)).thenReturn(List.of(a, b));
    when(bytes.send(org.mockito.ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
        .thenReturn(ok());

    assertThat(relay.relayBatch(Long.MAX_VALUE)).isEqualTo(2);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<ProducerRecord<String, byte[]>> sent =
        ArgumentCaptor.forClass(ProducerRecord.class);
    verify(bytes, times(2)).send(sent.capture());
    ProducerRecord<String, byte[]> first = sent.getAllValues().get(0);
    assertThat(first.topic()).isEqualTo("sos.status.updated");
    assertThat(first.key()).isEqualTo("sos-1");
    assertThat(new String(first.value(), StandardCharsets.UTF_8)).isEqualTo("{\"n\":1}");
    assertThat(
            new String(
                first.headers().lastHeader(SosEventProducer.EVENT_ID_HEADER).value(),
                StandardCharsets.UTF_8))
        .isEqualTo(a.getEventId().toString());
    assertThat(new String(sent.getAllValues().get(1).value(), StandardCharsets.UTF_8))
        .isEqualTo("{\"n\":2}");
    InOrder order = inOrder(repo);
    order.verify(repo).markSent(eq(1L), any());
    order.verify(repo).markSent(eq(2L), any());
  }

  /** Kafka down: nothing after the failed row goes out, so per-key order holds. */
  @Test
  void aRetriableFailure_stopsTheBatch_recordsIt_andBacksOff() {
    when(repo.findPending(OutboxRelay.BATCH))
        .thenReturn(List.of(row(1, "k"), row(2, "k"), row(3, "k")));
    when(bytes.send(org.mockito.ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
        .thenReturn(ok())
        .thenReturn(failed(new TimeoutException("broker down")));

    assertThat(relay.relayBatch(Long.MAX_VALUE)).isEqualTo(1);

    verify(bytes, times(2))
        .send(org.mockito.ArgumentMatchers.<ProducerRecord<String, byte[]>>any());
    verify(repo).markSent(eq(1L), any());
    verify(repo, never()).markSent(eq(2L), any());
    verify(repo).recordFailure(eq(2L), anyString());
    assertThat(meters.counter("sos.outbox.send.failed", "topic", "sos.status.updated").count())
        .isEqualTo(1);

    // Within the 200 ms backoff the next run sends nothing and does not even read.
    clock.addAndGet(100_000_000L);
    assertThat(relay.relayBatch(Long.MAX_VALUE)).isZero();
    verify(repo, times(1)).findPending(anyInt());

    // After it, the run reads again.
    clock.addAndGet(200_000_000L);
    relay.relayBatch(Long.MAX_VALUE);
    verify(repo, times(2)).findPending(anyInt());
  }

  @Test
  void backoff_doubles_upToTenSeconds() {
    when(repo.findPending(OutboxRelay.BATCH)).thenReturn(List.of(row(1, "k")));
    when(bytes.send(org.mockito.ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
        .thenReturn(failed(new TimeoutException("down")));
    List<Long> waits = new ArrayList<>();
    for (int i = 0; i < 9; i++) {
      relay.relayBatch(Long.MAX_VALUE);
      waits.add(relay.currentBackoffMs());
      clock.addAndGet(20_000_000_000L);
    }
    assertThat(waits)
        .containsExactly(200L, 400L, 800L, 1_600L, 3_200L, 6_400L, 10_000L, 10_000L, 10_000L);
  }

  /** A record Kafka will never take: dead, counted, and the relay moves on. */
  @Test
  void aPermanentFailure_marksTheRowDead_andGoesOn() {
    when(repo.findPending(OutboxRelay.BATCH)).thenReturn(List.of(row(1, "a"), row(2, "b")));
    when(bytes.send(org.mockito.ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
        .thenReturn(failed(new RecordTooLargeException("too big")))
        .thenReturn(ok());

    assertThat(relay.relayBatch(Long.MAX_VALUE)).isEqualTo(1);

    verify(repo).markDead(eq(1L), any(), anyString());
    verify(repo).markSent(eq(2L), any());
    verify(repo, never()).recordFailure(anyLong(), anyString());
    assertThat(meters.counter("sos.outbox.dead", "topic", "sos.status.updated").count())
        .isEqualTo(1);
    assertThat(relay.currentBackoffMs()).isZero();
  }

  @Test
  void aSendThatThrowsAtOnce_isHandledLikeAFailedOne() {
    when(repo.findPending(OutboxRelay.BATCH)).thenReturn(List.of(row(1, "k")));
    when(bytes.send(org.mockito.ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
        .thenThrow(new TimeoutException("max.block.ms"));

    assertThat(relay.relayBatch(Long.MAX_VALUE)).isZero();

    verify(repo).recordFailure(eq(1L), anyString());
  }

  /** The time budget keeps a run well inside the ShedLock lease. */
  @Test
  void anExhaustedBudget_stopsTakingRows() {
    when(repo.findPending(OutboxRelay.BATCH)).thenReturn(List.of(row(1, "k"), row(2, "k")));
    when(bytes.send(org.mockito.ArgumentMatchers.<ProducerRecord<String, byte[]>>any()))
        .thenAnswer(
            inv -> {
              clock.addAndGet(OutboxRelay.BUDGET.toNanos());
              return ok();
            });

    assertThat(relay.relayBatch(OutboxRelay.BUDGET.toNanos())).isEqualTo(1);
    verify(repo, never()).markSent(eq(2L), any());
  }

  @Test
  void inactive_neverReads() {
    new OutboxRelay(repo, bytes, meters, false, 200, clock::get).relay();

    verifyNoInteractions(repo, bytes);
  }

  @Test
  void cleanup_deletesInChunks_untilAShortOne() {
    when(repo.deleteSentBefore(any(), eq(OutboxRelay.CLEANUP_CHUNK)))
        .thenReturn(OutboxRelay.CLEANUP_CHUNK, OutboxRelay.CLEANUP_CHUNK, 12);
    when(repo.deleteDeadBefore(any(), anyInt())).thenReturn(0);

    relay.cleanup();

    verify(repo, times(3)).deleteSentBefore(any(), eq(OutboxRelay.CLEANUP_CHUNK));
    verify(repo, times(1)).deleteDeadBefore(any(), anyInt());
  }

  @Test
  void gauges_reportPendingAndLag() {
    when(repo.countPending()).thenReturn(7L);
    when(repo.oldestPendingAgeSeconds(any())).thenReturn(List.of(42.9));

    assertThat(meters.get("sos.outbox.pending").gauge().value()).isEqualTo(7);
    assertThat(meters.get("sos.outbox.lag.seconds").gauge().value()).isEqualTo(42);

    when(repo.oldestPendingAgeSeconds(any())).thenReturn(List.of());
    assertThat(meters.get("sos.outbox.lag.seconds").gauge().value()).isZero();
  }
}
