package com.autofik.sos.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.autofik.sos.domain.entity.BillingTokenCut;
import com.autofik.sos.domain.entity.BillingTokenCut.State;
import com.autofik.sos.domain.entity.Mechanic;
import com.autofik.sos.repository.BillingTokenCutRepository;
import com.autofik.sos.service.MedusaService;
import com.autofik.sos.service.impl.BillingActivationService;
import com.autofik.sos.service.impl.BillingTokenCutter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The billing token ledger end to end: real Postgres, real billing HTTP client, billing itself a
 * local HTTP server that, like the real one, never cuts the same request id twice. The sweep's own
 * timer is set to an hour, so each test runs it by hand.
 */
class BillingLedgerIntegrationTest extends FlowTestSupport {

  private static final double SOS_LAT = 11.5564;
  private static final double SOS_LNG = 104.9282;
  private static final String PROBLEM_TYPE = "TOW";
  private static final String KEY = "it-service-key";
  // The client's read timeout below is 2 s; a slower reply is a timeout with an unknown outcome.
  private static final long SLOWER_THAN_TIMEOUT_MS = 3_000;

  private record Call(String path, String body) {}

  private static final List<Call> CALLS = new CopyOnWriteArrayList<>();
  private static final Set<String> CUT_IDS = ConcurrentHashMap.newKeySet();
  // Per consume call, in order: an HTTP status to fail with, or "slow" (cut, then answer too late).
  private static final Queue<String> CONSUME_SCRIPT = new ConcurrentLinkedQueue<>();
  private static final HttpServer BILLING = startBilling();

  private static HttpServer startBilling() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/internal/billings/verify", BillingLedgerIntegrationTest::verify);
      server.createContext(
          "/internal/billings/tokens/consume", BillingLedgerIntegrationTest::consume);
      server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
      server.start();
      return server;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void verify(HttpExchange ex) throws IOException {
    String query = ex.getRequestURI().getRawQuery();
    reply(
        ex,
        200,
        "{\"status\":\"success\",\"code\":\"BILLING_VERIFY_SUCCESS\",\"data\":{\"userId\":\""
            + group(query, "userId=([^&]+)")
            + "\",\"userRole\":\"USER\",\"expired\":false,\"billingId\":\"b-1\","
            + "\"planId\":\"plan_it\",\"tier\":\"Starter\",\"tokenBalance\":400,\"canUse\":true}}");
  }

  private static void consume(HttpExchange ex) throws IOException {
    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    CALLS.add(new Call(ex.getRequestURI().getPath(), body));
    String requestId = group(body, "\"requestId\":\"([^\"]+)\"");
    String step = CONSUME_SCRIPT.poll();
    if (step != null && !step.equals("slow")) {
      reply(ex, Integer.parseInt(step), "{\"status\":\"error\",\"message\":\"boom\"}");
      return;
    }
    boolean replayed = !CUT_IDS.add(requestId);
    if ("slow".equals(step)) {
      try {
        Thread.sleep(SLOWER_THAN_TIMEOUT_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    reply(
        ex,
        200,
        "{\"status\":\"success\",\"code\":\"TOKEN_CONSUME_SUCCESS\",\"data\":{\"userId\":\""
            + group(body, "\"userId\":\"([^\"]+)\"")
            + "\",\"billingId\":\"b-1\",\"requestId\":\""
            + requestId
            + "\",\"consumed\":1,\"tokenBalance\":399,\"alreadyProcessed\":"
            + replayed
            + "}}");
  }

  private static void reply(HttpExchange ex, int status, String json) throws IOException {
    byte[] out = json.getBytes(StandardCharsets.UTF_8);
    try {
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(status, out.length);
      ex.getResponseBody().write(out);
    } catch (IOException ignored) {
      // The client already gave up (timeout test).
    } finally {
      ex.close();
    }
  }

  private static String group(String text, String regex) {
    Matcher m = Pattern.compile(regex).matcher(text == null ? "" : text);
    return m.find() ? m.group(1) : "";
  }

  @DynamicPropertySource
  static void billing(DynamicPropertyRegistry r) {
    r.add("billing.enabled", () -> "true");
    r.add("billing.base-url", () -> "http://127.0.0.1:" + BILLING.getAddress().getPort());
    r.add("billing.service-key", () -> KEY);
    r.add("billing.verify-path", () -> "/internal/billings/verify");
    r.add("billing.consume-path", () -> "/internal/billings/tokens/consume");
    r.add("billing.connect-timeout-ms", () -> "2000");
    r.add("billing.read-timeout-ms", () -> "2000");
    r.add("billing.allowed-tiers.customer", () -> "");
    r.add("billing.allowed-tiers.mechanic", () -> "");
    r.add("sos.billing.cut-ledger.enabled", () -> "true");
    r.add("sos.billing.cut-sweep.enabled", () -> "true");
    r.add("sos.billing.cut-sweep.interval-ms", () -> "3600000");
  }

  @Autowired private BillingActivationService billingActivationService;
  @Autowired private BillingTokenCutter cutter;
  @Autowired private BillingTokenCutRepository cuts;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private TransactionTemplate transactionTemplate;

  @BeforeEach
  void resetBilling() {
    CALLS.clear();
    CONSUME_SCRIPT.clear();
    billingActivationService.clearCache();
    when(medusaService.fetchAppVersion()).thenReturn(new MedusaService.AppReleaseStatus(0, 0));
  }

  private static List<Call> consumesFor(String requestId) {
    Predicate<Call> p = c -> c.body().contains("\"requestId\":\"" + requestId + "\"");
    return CALLS.stream().filter(p).toList();
  }

  private BillingTokenCut rowOf(String requestId) {
    return cuts.findById(requestId).orElseThrow(() -> new AssertionError("no row " + requestId));
  }

  private void awaitState(String requestId, State state) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 20_000;
    while (System.currentTimeMillis() < deadline) {
      if (cuts.findById(requestId).map(r -> r.getState() == state).orElse(false)) return;
      Thread.sleep(100);
    }
    assertThat(rowOf(requestId).getState()).as(requestId).isEqualTo(state);
  }

  private void awaitAttempts(String requestId, int attempts) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 20_000;
    while (System.currentTimeMillis() < deadline) {
      if (cuts.findById(requestId).map(r -> r.getAttempts() >= attempts).orElse(false)) return;
      Thread.sleep(100);
    }
    assertThat(rowOf(requestId).getAttempts()).as(requestId).isGreaterThanOrEqualTo(attempts);
  }

  /** Makes a DUE row due now, as if its backoff had run out. */
  private void dueNow(String requestId) {
    jdbc.update(
        "UPDATE billing_token_cut SET next_attempt_at = ? WHERE request_id = ?",
        LocalDateTime.now().minusSeconds(1),
        requestId);
  }

  @Test
  void completingTheJob_recordsBothCuts_andTheFastPathCutsThem() throws Exception {
    Driver d = newDriver();
    Mechanic m = skilledMechanic(SOS_LAT, SOS_LNG, PROBLEM_TYPE);
    UUID sosId = createSosOk(d);

    completeJob(d, m, sosId);

    awaitState(sosId + ":customer", State.CUT);
    awaitState(sosId + ":mechanic", State.CUT);
    assertThat(rowOf(sosId + ":customer").getBilledId()).isEqualTo(d.user().getUserId());
    assertThat(rowOf(sosId + ":mechanic").getBilledId()).isEqualTo(m.getMechanicId());
    assertThat(consumesFor(sosId + ":customer")).hasSize(1);
    assertThat(sosStatus(d, sosId)).isEqualTo("COMPLETED");
    int amount = rowOf(sosId + ":mechanic").getAmount();
    HttpResponse<String> receipt =
        send(
            req("/api/v1/sos/" + sosId)
                .header("mechanic-context", mechanicContext(m.getMechanicId()))
                .GET());
    assertThat(parse(receipt.body()).get("tokensCharged").asInt()).isEqualTo(amount);
  }

  @Test
  void billing503_thenTheSweep_cutsWithTheSameRequestId() throws Exception {
    Driver d = newDriver();
    Mechanic m = skilledMechanic(SOS_LAT, SOS_LNG, PROBLEM_TYPE);
    UUID sosId = createSosOk(d);
    String id = sosId + ":customer";
    CONSUME_SCRIPT.add("503");

    completeJob(d, m, sosId);
    awaitState(sosId + ":mechanic", State.CUT);
    awaitAttempts(id, 1);
    assertThat(rowOf(id).getState()).as("the 503 left it due").isEqualTo(State.DUE);

    dueNow(id);
    cutter.sweep();

    assertThat(rowOf(id).getState()).isEqualTo(State.CUT);
    assertThat(consumesFor(id)).hasSize(2);
    assertThat(sosStatus(d, sosId)).isEqualTo("COMPLETED");
  }

  /** Billing cut the token but answered too late: the retry sends the same id and is a replay. */
  @Test
  void timeoutWithUnknownOutcome_thenTheSweep_isAReplay_notASecondToken() throws Exception {
    Driver d = newDriver();
    Mechanic m = skilledMechanic(SOS_LAT, SOS_LNG, PROBLEM_TYPE);
    UUID sosId = createSosOk(d);
    String id = sosId + ":customer";
    CONSUME_SCRIPT.add("slow");

    completeJob(d, m, sosId);
    awaitAttempts(id, 1);
    assertThat(rowOf(id).getState()).isEqualTo(State.DUE);
    assertThat(CUT_IDS).as("billing did cut it").contains(id);

    dueNow(id);
    cutter.sweep();

    assertThat(rowOf(id).getState()).isEqualTo(State.CUT);
    assertThat(consumesFor(id)).hasSize(2);
  }

  /** The pod died after the commit, before the fast path: the sweep still cuts. */
  @Test
  void killedAfterCommit_theSweepCutsTheDueRows() throws Exception {
    UUID sosId = createSosOk(newDriver());
    UUID billed = UUID.randomUUID();
    LocalDateTime past = LocalDateTime.now().minusMinutes(3);
    transactionTemplate.executeWithoutResult(
        s -> cuts.insertDue(sosId + ":customer", sosId, "CUSTOMER", billed, past, past, 20));

    cutter.sweep();

    assertThat(rowOf(sosId + ":customer").getState()).isEqualTo(State.CUT);
    assertThat(consumesFor(sosId + ":customer")).hasSize(1);
  }

  @Test
  void aRolledBackCompletion_recordsNoCut() {
    UUID sosId = UUID.randomUUID();

    assertThatThrownBy(
            () ->
                transactionTemplate.executeWithoutResult(
                    s -> {
                      cutter.onCompleted(sosId, UUID.randomUUID(), UUID.randomUUID());
                      throw new IllegalStateException("forced rollback");
                    }))
        .hasMessage("forced rollback");

    assertThat(cuts.findById(sosId + ":customer")).isEmpty();
    assertThat(cuts.findById(sosId + ":mechanic")).isEmpty();
  }

  @Test
  void insertDue_twice_keepsOneRow() throws Exception {
    UUID sosId = createSosOk(newDriver());
    LocalDateTime now = LocalDateTime.now();
    String id = sosId + ":customer";
    transactionTemplate.executeWithoutResult(
        s -> {
          cuts.insertDue(id, sosId, "CUSTOMER", UUID.randomUUID(), now.plusHours(1), now, 20);
          cuts.insertDue(id, sosId, "CUSTOMER", UUID.randomUUID(), now.plusHours(1), now, 20);
        });

    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM billing_token_cut WHERE request_id = ?", Long.class, id))
        .isEqualTo(1);
    assertThat(cuts.finish(id, "CUT", 1, now, null)).isEqualTo(1);
    assertThat(cuts.finish(id, "GAVE_UP", 0, now, "late"))
        .as("a finished row is never moved again")
        .isZero();
  }

  // ── helpers (as BillingFlowIntegrationTest) ────────────────────────────────

  /** Bid, accept, on the way, arrival confirmed, work started, completion approved. */
  private void completeJob(Driver d, Mechanic m, UUID sosId) throws Exception {
    assignMechanic(d, m, sosId);
    assertThat(updateStatus(m, sosId, "ON_THE_WAY").statusCode()).isEqualTo(200);
    arrive(d, m, sosId);
    HttpResponse<String> started = updateStatus(m, sosId, "IN_PROGRESS");
    assertThat(started.statusCode()).as(started.body()).isEqualTo(200);

    HttpResponse<String> proposed =
        send(
            req("/api/v1/sos/" + sosId + "/completion")
                .header("mechanic-context", mechanicContext(m.getMechanicId()))
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"mechanicId\":\""
                            + m.getMechanicId()
                            + "\",\"toStatus\":\"COMPLETED\"}")));
    assertThat(proposed.statusCode()).as(proposed.body()).isEqualTo(201);
    UUID historyId = UUID.fromString(parse(proposed.body()).get("id").asString());

    HttpResponse<String> before =
        send(
            req("/api/v1/sos/" + sosId)
                .header("mechanic-context", mechanicContext(m.getMechanicId()))
                .GET());
    assertThat(parse(before.body()).get("tokenCost").get("onComplete").asInt()).isPositive();
    assertThat(parse(before.body()).get("tokenCost").has("onRelease"))
        .as("too late to release")
        .isFalse();

    HttpResponse<String> approved = answerRequest(d, historyId, "ACCEPTED");
    assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);
    assertThat(parse(approved.body()).get("tokensCharged").asInt())
        .as("the row written in the same transaction is in the answer")
        .isPositive();
  }

  private HttpResponse<String> updateStatus(Mechanic m, UUID sosId, String to) throws Exception {
    return send(
        req("/api/v1/sos/" + sosId + "/status?toStatus=" + to)
            .header("mechanic-context", mechanicContext(m.getMechanicId()))
            .method("PATCH", HttpRequest.BodyPublishers.noBody()));
  }
}
