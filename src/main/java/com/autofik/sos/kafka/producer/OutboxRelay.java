package com.autofik.sos.kafka.producer;

import com.autofik.sos.domain.entity.EventOutbox;
import com.autofik.sos.repository.EventOutboxRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.IntUnaryOperator;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.RecordBatchTooLargeException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sends {@code event_outbox} rows to Kafka, one pod at a time (ShedLock), oldest id first.
 *
 * <ul>
 *   <li>Each send waits for Kafka's acknowledgement before the row is marked sent; no database
 *       transaction is held while sending.
 *   <li>A failure that may pass (broker down, timeout) stops the batch, so nothing after it goes
 *       out first and per-key order holds. The relay then waits 200 ms, doubling to 10 s.
 *   <li>A failure that can never pass (record too large, invalid topic) marks the row dead and the
 *       relay moves on; that key's order is broken at that point, which the dead counter shows.
 *   <li>A run stops taking rows after {@link #BUDGET}; with a {@link #SEND_TIMEOUT} per send it
 *       ends well inside the 30 s lock, so a second pod cannot start while this one is still
 *       sending. Only a stall longer than that (GC pause, frozen node) lets two run at once, and
 *       then the result is a repeat with the same eventId, which consumers drop.
 * </ul>
 *
 * <p>Runs when {@code sos.outbox.relay-enabled} or {@code sos.outbox.write-enabled} is on, so rows
 * are never written with nothing to send them.
 */
@Component
@Slf4j
public class OutboxRelay {

  static final int BATCH = 200;
  static final Duration BUDGET = Duration.ofSeconds(10);
  static final Duration SEND_TIMEOUT = Duration.ofSeconds(5);
  static final long MAX_BACKOFF_MS = 10_000;
  static final int CLEANUP_CHUNK = 5_000;
  static final int CLEANUP_MAX_CHUNKS = 200;
  static final Duration KEEP_SENT = Duration.ofDays(3);
  static final Duration KEEP_DEAD = Duration.ofDays(30);

  private final EventOutboxRepository outbox;
  private final KafkaTemplate<String, byte[]> bytes;
  private final MeterRegistry meters;
  private final boolean active;
  private final long pollMs;
  private final LongSupplier nanoTime;

  // Only the lock holder sends, so these are touched by one thread at a time.
  private long backoffMs;
  private long backoffUntilNanos;

  @Autowired
  public OutboxRelay(
      EventOutboxRepository outbox,
      @Qualifier("deadLetterBytesTemplate") KafkaTemplate<String, byte[]> bytes,
      MeterRegistry meters,
      @Value("${sos.outbox.relay-enabled}") boolean relayEnabled,
      @Value("${sos.outbox.write-enabled}") boolean writeEnabled,
      @Value("${sos.outbox.poll-interval-ms}") long pollMs) {
    this(outbox, bytes, meters, relayEnabled || writeEnabled, pollMs, System::nanoTime);
  }

  OutboxRelay(
      EventOutboxRepository outbox,
      KafkaTemplate<String, byte[]> bytes,
      MeterRegistry meters,
      boolean active,
      long pollMs,
      LongSupplier nanoTime) {
    this.outbox = outbox;
    this.bytes = bytes;
    this.meters = meters;
    this.active = active;
    this.pollMs = Math.max(1, pollMs);
    this.nanoTime = nanoTime;
    if (active) {
      meters.gauge("sos.outbox.pending", this, r -> r.safe(() -> r.outbox.countPending()));
      meters.gauge("sos.outbox.lag.seconds", this, OutboxRelay::lagSeconds);
    }
  }

  @Scheduled(fixedDelayString = "${sos.outbox.poll-interval-ms}")
  @SchedulerLock(name = "outboxRelay", lockAtMostFor = "PT30S")
  public void relay() {
    if (active) {
      relayBatch(BUDGET.toNanos());
    }
  }

  /** One run; returns how many rows were sent. */
  int relayBatch(long budgetNanos) {
    long start = nanoTime.getAsLong();
    if (start - backoffUntilNanos < 0) {
      return 0;
    }
    int sent = 0;
    List<EventOutbox> rows = outbox.findPending(BATCH);
    for (EventOutbox row : rows) {
      if (nanoTime.getAsLong() - start >= budgetNanos) {
        break;
      }
      try {
        bytes.send(record(row)).get(SEND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        outbox.markSent(row.getId(), LocalDateTime.now());
        meters.counter("sos.outbox.sent", "topic", row.getTopic()).increment();
        backoffMs = 0;
        sent++;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return sent;
      } catch (Exception e) {
        Throwable cause = rootOf(e);
        if (isPermanent(cause)) {
          outbox.markDead(row.getId(), LocalDateTime.now(), describe(cause));
          meters.counter("sos.outbox.dead", "topic", row.getTopic()).increment();
          log.error(
              "Outbox row {} dead topic={}: {}", row.getId(), row.getTopic(), describe(cause));
          continue;
        }
        outbox.recordFailure(row.getId(), describe(cause));
        meters.counter("sos.outbox.send.failed", "topic", row.getTopic()).increment();
        backoffMs = backoffMs == 0 ? pollMs : Math.min(backoffMs * 2, MAX_BACKOFF_MS);
        backoffUntilNanos = nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(backoffMs);
        log.warn("Outbox relay backing off {} ms: {}", backoffMs, describe(cause));
        return sent;
      }
    }
    return sent;
  }

  /** Tests: the current wait after failed sends. */
  long currentBackoffMs() {
    return backoffMs;
  }

  /** Deletes sent rows after {@link #KEEP_SENT} and dead ones after {@link #KEEP_DEAD}. */
  @Scheduled(cron = "${sos.outbox.cleanup-cron}")
  @SchedulerLock(name = "outboxCleanup", lockAtMostFor = "PT30M")
  public void cleanup() {
    LocalDateTime now = LocalDateTime.now();
    int sent = deleteInChunks(n -> outbox.deleteSentBefore(now.minus(KEEP_SENT), n));
    int dead = deleteInChunks(n -> outbox.deleteDeadBefore(now.minus(KEEP_DEAD), n));
    if (sent + dead > 0) {
      log.info("Outbox cleanup removed {} sent and {} dead rows", sent, dead);
    }
  }

  private static int deleteInChunks(IntUnaryOperator deleteChunk) {
    int total = 0;
    for (int i = 0; i < CLEANUP_MAX_CHUNKS; i++) {
      int n = deleteChunk.applyAsInt(CLEANUP_CHUNK);
      total += n;
      if (n < CLEANUP_CHUNK) {
        break;
      }
    }
    return total;
  }

  private static ProducerRecord<String, byte[]> record(EventOutbox row) {
    ProducerRecord<String, byte[]> record =
        new ProducerRecord<>(
            row.getTopic(), row.getMsgKey(), row.getPayload().getBytes(StandardCharsets.UTF_8));
    record
        .headers()
        .add(
            SosEventProducer.EVENT_ID_HEADER,
            row.getEventId().toString().getBytes(StandardCharsets.UTF_8));
    return record;
  }

  static boolean isPermanent(Throwable cause) {
    return cause instanceof RecordTooLargeException
        || cause instanceof RecordBatchTooLargeException
        || cause instanceof InvalidTopicException
        || cause instanceof SerializationException;
  }

  private static Throwable rootOf(Throwable e) {
    Throwable t = e;
    while (t.getCause() != null && t.getCause() != t) {
      if (isPermanent(t)) {
        return t;
      }
      t = t.getCause();
    }
    return t;
  }

  // Class name and message, cut to fit last_error; Kafka errors name topics, never payloads.
  private static String describe(Throwable t) {
    String s = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
    return s.length() > 300 ? s.substring(0, 300) : s;
  }

  private double lagSeconds() {
    return safe(
        () -> {
          List<Number> age = outbox.oldestPendingAgeSeconds(LocalDateTime.now());
          return age.isEmpty() || age.get(0) == null ? 0 : age.get(0).longValue();
        });
  }

  // A gauge is read on every scrape: a failed query shows as no value rather than an error.
  private double safe(LongSupplier query) {
    try {
      return query.getAsLong();
    } catch (RuntimeException e) {
      return Double.NaN;
    }
  }
}
