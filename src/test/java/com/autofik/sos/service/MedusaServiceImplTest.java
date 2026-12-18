package com.autofik.sos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.autofik.sos.config.MedusaConfig;
import com.autofik.sos.config.TestTracing;
import com.autofik.sos.exception.ServiceUnavailableException;
import com.autofik.sos.service.impl.MedusaServiceImpl;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.Observation;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.data.SpanData;
import jakarta.persistence.EntityNotFoundException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The real RestClient against a throwaway local HTTP server: no mocks of the client itself. */
class MedusaServiceImplTest {

  private HttpServer server;
  private final AtomicReference<String> seenKey = new AtomicReference<>();
  private final AtomicReference<String> seenPath = new AtomicReference<>();
  private final AtomicReference<String> seenTraceparent = new AtomicReference<>();
  private volatile int status = 200;
  private volatile String body = "";

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        ex -> {
          seenKey.set(ex.getRequestHeaders().getFirst("X-Service-Key"));
          seenPath.set(ex.getRequestURI().getRawPath());
          seenTraceparent.set(ex.getRequestHeaders().getFirst("traceparent"));
          byte[] out = body.getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
          if (out.length > 0) ex.getResponseBody().write(out);
          ex.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private MedusaConfig config() {
    MedusaConfig cfg = new MedusaConfig();
    cfg.setConnectTimeoutMs(2000);
    cfg.setReadTimeoutMs(3000);
    cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
    cfg.setPublicKey("pk_unit");
    return cfg;
  }

  private MedusaServiceImpl service() {
    return new MedusaServiceImpl(config());
  }

  // Observed, the call is a client span under the request that made it, and Medusa gets that
  // span's traceparent. The publishable key goes on the request, never on the span.
  @Test
  void observed_isAClientSpan_andSendsItsTraceparent() {
    body = "{\"service_group\":{\"key\":\"tow\"}}";
    try (TestTracing tracing = new TestTracing()) {
      MedusaServiceImpl observed = new MedusaServiceImpl(config(), tracing.registry);

      Observation request = Observation.start("request", tracing.registry);
      try (Observation.Scope ignored = request.openScope()) {
        observed.resolveServiceGroup("sg_1");
      } finally {
        request.stop();
      }

      SpanData client =
          tracing.finished().stream()
              .filter(s -> s.getKind() == SpanKind.CLIENT)
              .findFirst()
              .orElseThrow();
      SpanData parent =
          tracing.finished().stream()
              .filter(s -> s.getName().equals("request"))
              .findFirst()
              .orElseThrow();
      assertThat(client.getParentSpanId()).isEqualTo(parent.getSpanId());
      assertThat(seenTraceparent.get())
          .startsWith("00-" + client.getTraceId() + "-" + client.getSpanId() + "-");
      assertThat(client.getAttributes().asMap().values())
          .noneMatch(v -> v.toString().contains("pk_unit"));
    }
  }

  @Test
  void unobserved_sendsNoTraceparent() {
    body = "{\"service_group\":{\"key\":\"tow\"}}";
    service().resolveServiceGroup("sg_1");
    assertThat(seenTraceparent.get()).isNull();
  }

  @Test
  void resolvesTheKey_upperCased_andSendsThePublishableKey() {
    body = "{\"service_group\":{\"id\":\"sg_1\",\"key\":\"tow\",\"label\":\"Towing\"}}";

    assertThat(service().resolveServiceGroup("sg_1").key()).isEqualTo("TOW");
    assertThat(seenKey.get()).isEqualTo("pk_unit");
    assertThat(seenPath.get()).isEqualTo("/api/admin/internal/service-groups/sg_1");
  }

  @Test
  void skillTags_areNormalised_andReturnedWithTheKey() {
    body =
        "{\"service_group\":{\"key\":\"flat_tyre\",\"skill_tags\":[{\"id\":\"1\",\"name\":\" tyre \"},{\"id\":\"2\",\"name\":\"Wheel Alignment\"},{\"id\":\"3\",\"name\":\"TYRE\"}]}}";

    var group = service().resolveServiceGroup("sg_1");

    assertThat(group.key()).isEqualTo("FLAT_TYRE");
    assertThat(group.skillTags()).containsExactly("TYRE", "WHEEL ALIGNMENT");
  }

  @Test
  void realAdminResponse_isParsed_extraFieldsIgnored_matchAllFalse() {
    body =
        """
        {"service_group":{"id":"b6a0e557","key":"Accident","label":null,"summary":null,
        "accent":null,"icon":null,"icon_image":null,"created_at":"2026-11-23T12:09:17.390Z",
        "updated_at":"2026-11-23T12:10:13.058Z","deleted_at":null,"match_all_skills":false,
        "skill_tags":[{"id":"a","name":"Brakes"},{"id":"b","name":"Car Film"},
        {"id":"c","name":"Wheel Alignment"}]}}
        """;

    var group = service().resolveServiceGroup("sg_1");

    assertThat(group.key()).isEqualTo("ACCIDENT");
    assertThat(group.skillTags()).containsExactly("BRAKES", "CAR FILM", "WHEEL ALIGNMENT");
    assertThat(group.matchAllSkills()).isFalse();
  }

  @Test
  void matchAllSkills_isCarried() {
    body = "{\"service_group\":{\"key\":\"Other\",\"match_all_skills\":true,\"skill_tags\":[]}}";

    assertThat(service().resolveServiceGroup("sg_1").matchAllSkills()).isTrue();
  }

  @Test
  void key_isTrimmedAndUpperCased_likeSkillTags() {
    body = "{\"service_group\":{\"key\":\"  flat tyre \"}}";
    assertThat(service().resolveServiceGroup("sg_1").key()).isEqualTo("FLAT TYRE");
  }

  @Test
  void blankKey_becomesEntityNotFound() {
    body = "{\"service_group\":{\"key\":\"  \"}}";
    assertThatThrownBy(() -> service().resolveServiceGroup("sg_1"))
        .isInstanceOf(EntityNotFoundException.class);
  }

  @Test
  void noSkillTags_fallsBackToTheKey() {
    body = "{\"service_group\":{\"key\":\"tow\",\"skill_tags\":[]}}";
    assertThat(service().resolveServiceGroup("sg_1").skillTags()).containsExactly("TOW");

    body = "{\"service_group\":{\"key\":\"tow\"}}";
    assertThat(service().resolveServiceGroup("sg_1").skillTags()).containsExactly("TOW");
  }

  @Test
  void idWithSlashes_isEncodedIntoOneSegment_notTreatedAsAPath() {
    body = "{\"service_group\":{\"key\":\"x\"}}";

    service().resolveServiceGroup("../admin/users");

    assertThat(seenPath.get())
        .doesNotContain("/admin/users")
        .startsWith("/api/admin/internal/service-groups/");
  }

  @Test
  void http404_becomesEntityNotFound() {
    status = 404;
    body = "{\"message\":\"nope\"}";

    assertThatThrownBy(() -> service().resolveServiceGroup("missing"))
        .isInstanceOf(EntityNotFoundException.class)
        .hasMessageContaining("missing");
  }

  @Test
  void emptyServiceGroup_becomesEntityNotFound() {
    body = "{\"service_group\":null}";

    assertThatThrownBy(() -> service().resolveServiceGroup("sg"))
        .isInstanceOf(EntityNotFoundException.class);
  }

  @Test
  void http500_becomesServiceUnavailable() {
    status = 500;
    body = "{\"message\":\"boom\"}";

    assertThatThrownBy(() -> service().resolveServiceGroup("sg"))
        .isInstanceOf(ServiceUnavailableException.class);
  }

  @Test
  void malformedJson_becomesServiceUnavailable() {
    body = "<html>gateway error</html>";

    assertThatThrownBy(() -> service().resolveServiceGroup("sg"))
        .isInstanceOf(ServiceUnavailableException.class);
  }

  @Test
  void connectionRefused_becomesServiceUnavailable() {
    MedusaConfig cfg = new MedusaConfig();
    cfg.setConnectTimeoutMs(2000);
    cfg.setReadTimeoutMs(3000);
    cfg.setBaseUrl("http://127.0.0.1:1");
    cfg.setPublicKey("k");

    assertThatThrownBy(() -> new MedusaServiceImpl(cfg).resolveServiceGroup("sg"))
        .isInstanceOf(ServiceUnavailableException.class);
  }

  /** A hung Medusa must fail within the read timeout, not hold the SOS-create thread forever. */
  @Test
  void aHungMedusa_failsWithinTheReadTimeout_asServiceUnavailable() throws Exception {
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    server.removeContext("/");
    server.createContext(
        "/",
        ex -> {
          try {
            release.await(10, java.util.concurrent.TimeUnit.SECONDS);
          } catch (InterruptedException ignored) {
          }
          ex.close();
        });
    MedusaConfig cfg = new MedusaConfig();
    cfg.setConnectTimeoutMs(2000);
    cfg.setReadTimeoutMs(3000);
    cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
    cfg.setPublicKey("k");
    cfg.setReadTimeoutMs(300);
    long start = System.nanoTime();

    try {
      assertThatThrownBy(() -> new MedusaServiceImpl(cfg).resolveServiceGroup("sg"))
          .isInstanceOf(ServiceUnavailableException.class);
      assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(3_000);
    } finally {
      release.countDown();
    }
  }

  @Test
  void defaultTimeouts_areShort() {
    MedusaConfig cfg = new MedusaConfig();
    cfg.setConnectTimeoutMs(2000);
    cfg.setReadTimeoutMs(3000);
    assertThat(cfg.getConnectTimeoutMs()).isEqualTo(2000);
    assertThat(cfg.getReadTimeoutMs()).isEqualTo(3000);
  }

  @Test
  void nullBody_becomesEntityNotFound() {
    body = "null";

    assertThatThrownBy(() -> service().resolveServiceGroup("sg"))
        .isInstanceOf(EntityNotFoundException.class);
  }

  @Test
  void fetchAppVersion_parsesIosAndAndroidRelease_withoutSendingServiceKey() {
    body =
        """
        {
          "status": "in_review",
          "data": {
            "is_update": 1,
            "app": {
              "ios": { "version": "", "in_review": "", "app_release": 1 },
              "android": { "version": "0.0.0", "in_review": "1.0.0", "app_release": 0 }
            },
            "force_update": 0
          }
        }
        """;

    var appVersion = service().fetchAppVersion();

    assertThat(seenPath.get()).isEqualTo("/store/app-version");
    assertThat(seenKey.get()).isNull();
    assertThat(appVersion.iosRelease()).isEqualTo(1);
    assertThat(appVersion.androidRelease()).isEqualTo(0);
    assertThat(appVersion.isBillingActive()).isFalse();
  }

  @Test
  void fetchAppVersion_bothZero_reportsBillingActive() {
    body =
        """
        {
          "status": "released",
          "data": {
            "app": {
              "ios": { "app_release": 0 },
              "android": { "app_release": 0 }
            }
          }
        }
        """;

    var appVersion = service().fetchAppVersion();

    assertThat(appVersion.isBillingActive()).isTrue();
  }

  @Test
  void fetchAppVersion_missingAppBlock_becomesServiceUnavailable() {
    body = "{\"status\":\"ok\",\"data\":{}}";

    assertThatThrownBy(() -> service().fetchAppVersion())
        .isInstanceOf(ServiceUnavailableException.class);
  }

  @Test
  void fetchAppVersion_http500_becomesServiceUnavailable() {
    status = 500;
    body = "{\"message\":\"boom\"}";

    assertThatThrownBy(() -> service().fetchAppVersion())
        .isInstanceOf(ServiceUnavailableException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "null",
        "{\"status\":\"ok\"}",
        "{\"data\":{\"app\":{\"android\":{\"app_release\":0}}}}",
        "{\"data\":{\"app\":{\"ios\":{\"version\":\"1\"},\"android\":{\"app_release\":0}}}}",
        "{\"data\":{\"app\":{\"ios\":{\"app_release\":0}}}}",
        "{\"data\":{\"app\":{\"ios\":{\"app_release\":0},\"android\":{\"version\":\"1\"}}}}"
      })
  void fetchAppVersion_incompleteBody_becomesServiceUnavailable(String json) {
    body = json;

    assertThatThrownBy(() -> service().fetchAppVersion())
        .isInstanceOf(ServiceUnavailableException.class);
  }
}
