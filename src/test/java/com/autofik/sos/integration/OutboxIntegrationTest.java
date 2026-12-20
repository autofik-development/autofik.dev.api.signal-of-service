package com.autofik.sos.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.autofik.sos.config.KafkaConfig;
import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.dto.event.SosStatusUpdatedEvent;
import com.autofik.sos.kafka.producer.SosEventProducer;
import com.autofik.sos.repository.EventOutboxRepository;
import com.autofik.sos.repository.SosRequestRepository;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;

/**
 * The Kafka outbox end to end with the write switch on: real Postgres, real Kafka, the real relay
 * on its 200 ms timer. Each test keys its events by a fresh SOS id and reads them back with its own
 * consumer.
 */
class OutboxIntegrationTest extends FlowTestSupport {

  private static final String STATUS_TOPIC = KafkaConfig.TOPIC_SOS_STATUS_UPDATED;

  @DynamicPropertySource
  static void outbox(DynamicPropertyRegistry r) {
    r.add("sos.outbox.write-enabled", () -> "true");
  }

  @Autowired private SosEventProducer producer;
  @Autowired private EventOutboxRepository outbox;
  @Autowired private SosRequestRepository sosRequestRepository;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private JdbcTemplate jdbc;

  private static SosStatusUpdatedEvent status(UUID sosId, SosStatus from, SosStatus to) {
    return new SosStatusUpdatedEvent(
        sosId, UUID.randomUUID(), UUID.randomUUID(), from, to, LocalDateTime.now());
  }

  private static String header(ConsumerRecord<String, String> r, String name) {
    var h = r.headers().lastHeader(name);
    return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
  }

  /** Polls until {@code count} records with this key arrived, in arrival order. */
  private static List<ConsumerRecord<String, String>> awaitRecords(
      KafkaConsumer<String, String> consumer, String key, int count, Duration wait) {
    long deadline = System.currentTimeMillis() + wait.toMillis();
    List<ConsumerRecord<String, String>> got = new ArrayList<>();
    while (got.size() < count && System.currentTimeMillis() < deadline) {
      for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
        if (key.equals(r.key())) got.add(r);
      }
    }
    assertThat(got).as("records with key " + key).hasSize(count);
    return got;
  }

  /** Polls until {@code count} distinct eventIds with this key arrived; returns them first-seen. */
  private static List<String> awaitDistinctEventIds(
      KafkaConsumer<String, String> consumer, String key, int count, Duration wait) {
    long deadline = System.currentTimeMillis() + wait.toMillis();
    java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
    while (ids.size() < count && System.currentTimeMillis() < deadline) {
      for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
        if (key.equals(r.key())) ids.add(header(r, SosEventProducer.EVENT_ID_HEADER));
      }
    }
    assertThat(ids).as("distinct events with key " + key).hasSize(count);
    return new ArrayList<>(ids);
  }

  private long rowsFor(UUID sosId) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM event_outbox WHERE msg_key = ? AND topic = ?",
        Long.class,
        sosId.toString(),
        STATUS_TOPIC);
  }

  private List<String> eventIdsInIdOrder(UUID sosId) {
    return jdbc.queryForList(
        "SELECT event_id::text FROM event_outbox WHERE msg_key = ? AND topic = ? ORDER BY id",
        String.class,
        sosId.toString(),
        STATUS_TOPIC);
  }

  @Test
  void aCommittedEvent_isSentOnce_withTheRowsEventId_andTheJsonTheDirectPathSends()
      throws Exception {
    UUID sosId = UUID.randomUUID();
    SosStatusUpdatedEvent event = status(sosId, SosStatus.ACCEPTED, SosStatus.ON_THE_WAY);
    try (KafkaConsumer<String, String> events = tap(STATUS_TOPIC)) {
      transactionTemplate.executeWithoutResult(s -> producer.publishStatusUpdated(event));

      ConsumerRecord<String, String> rec =
          awaitRecords(events, sosId.toString(), 1, ofSec(30)).get(0);
      assertThat(header(rec, SosEventProducer.EVENT_ID_HEADER))
          .isEqualTo(eventIdsInIdOrder(sosId).get(0));
      assertThat(rec.value()).isEqualTo(KafkaConfig.kafkaObjectMapper().writeValueAsString(event));
      assertThat(header(rec, "__TypeId__")).isNull();
      assertThat(events.poll(Duration.ofSeconds(2))).as("sent once").isEmpty();
    }
  }

  @Test
  void aRolledBackTransaction_leavesNoRow_andSendsNothing() {
    UUID sosId = UUID.randomUUID();
    assertThatThrownBy(
            () ->
                transactionTemplate.executeWithoutResult(
                    s -> {
                      producer.publishStatusUpdated(
                          status(sosId, SosStatus.ACCEPTED, SosStatus.ON_THE_WAY));
                      throw new IllegalStateException("forced rollback");
                    }))
        .hasMessage("forced rollback");

    assertThat(rowsFor(sosId)).isZero();
  }

  /** A pod died after committing, before any relay sent the row: another relay still sends it. */
  @Test
  void aRowLeftBehindByADeadPod_isSentByTheRelay() throws Exception {
    UUID sosId = UUID.randomUUID();
    UUID eventId = UUID.randomUUID();
    String json =
        KafkaConfig.kafkaObjectMapper()
            .writeValueAsString(status(sosId, SosStatus.ACCEPTED, SosStatus.ON_THE_WAY));
    try (KafkaConsumer<String, String> events = tap(STATUS_TOPIC)) {
      outbox.insert(eventId, STATUS_TOPIC, sosId.toString(), json, LocalDateTime.now());

      ConsumerRecord<String, String> rec =
          awaitRecords(events, sosId.toString(), 1, ofSec(30)).get(0);
      assertThat(header(rec, SosEventProducer.EVENT_ID_HEADER)).isEqualTo(eventId.toString());
    }
  }

  /** Kafka unreachable: rows wait; once it is back they go out, in the order they were written. */
  @Test
  void kafkaPaused_rowsWait_thenDrainInOrder() throws Exception {
    UUID sosId = UUID.randomUUID();
    var docker = DockerClientFactory.instance().client();
    try (KafkaConsumer<String, String> events = tap(STATUS_TOPIC)) {
      events.poll(Duration.ofSeconds(1)); // join the group before the broker goes away
      docker.pauseContainerCmd(KAFKA.getContainerId()).exec();
      try {
        producer.publishStatusUpdated(status(sosId, SosStatus.PENDING, SosStatus.ACCEPTED));
        producer.publishStatusUpdated(status(sosId, SosStatus.ACCEPTED, SosStatus.ON_THE_WAY));
        producer.publishStatusUpdated(status(sosId, SosStatus.ON_THE_WAY, SosStatus.ARRIVED));
        Thread.sleep(8_000);
        assertThat(
                jdbc.queryForObject(
                    "SELECT count(*) FROM event_outbox"
                        + " WHERE msg_key = ? AND topic = ? AND sent_at IS NULL",
                    Long.class,
                    sosId.toString(),
                    STATUS_TOPIC))
            .as("nothing sent while Kafka is paused")
            .isEqualTo(3);
      } finally {
        docker.unpauseContainerCmd(KAFKA.getContainerId()).exec();
      }

      // A send that timed out while Kafka was paused may still have landed, so the relay sends it
      // again: at least once. Consumers drop the repeat by eventId; in first-seen order the
      // distinct ids must match the outbox order.
      List<String> firstSeen = awaitDistinctEventIds(events, sosId.toString(), 3, ofSec(60));
      assertThat(firstSeen).containsExactlyElementsOf(eventIdsInIdOrder(sosId));
    }
  }

  /**
   * Two status changes on one ticket from two threads. The ticket lock orders the transactions; the
   * outbox ids follow that order, and so does the topic.
   */
  @Test
  void twoChangesOnOneTicketFromTwoThreads_reachTheTopicInCommitOrder() throws Exception {
    UUID sosId = createSosOk(newDriver());
    List<String> lockOrder = new CopyOnWriteArrayList<>();
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (KafkaConsumer<String, String> events = tap(STATUS_TOPIC)) {
      List<Future<?>> done = new ArrayList<>();
      for (SosStatus to : List.of(SosStatus.ACCEPTED, SosStatus.CANCELLED)) {
        done.add(
            pool.submit(
                () -> {
                  start.await();
                  transactionTemplate.executeWithoutResult(
                      s -> {
                        sosRequestRepository.lockStatus(sosId);
                        lockOrder.add(to.name());
                        producer.publishStatusUpdated(status(sosId, SosStatus.PENDING, to));
                        sleepQuietly(300); // hold the lock so the other thread queues on it
                      });
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> f : done) f.get(30, TimeUnit.SECONDS);

      List<ConsumerRecord<String, String>> got =
          awaitRecords(events, sosId.toString(), 2, ofSec(30));
      assertThat(got)
          .extracting(r -> r.value().replaceAll(".*\"toStatus\":\"([A-Z_]+)\".*", "$1"))
          .containsExactlyElementsOf(lockOrder);
      assertThat(got)
          .extracting(r -> header(r, SosEventProducer.EVENT_ID_HEADER))
          .containsExactlyElementsOf(eventIdsInIdOrder(sosId));
    } finally {
      pool.shutdownNow();
    }
  }

  private static Duration ofSec(long s) {
    return Duration.ofSeconds(s);
  }

  private static void sleepQuietly(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
