package com.autofik.sos.exception;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.autofik.sos.dto.request.CreateSosRequest;
import jakarta.validation.Valid;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class ValidationInputLogTest {

  private final ValidationInputLog advice = new ValidationInputLog();

  @AfterEach
  void clearRequest() {
    RequestContextHolder.resetRequestAttributes();
  }

  /** The case that prompted this: snake_case keys, all dropped by Jackson, all fields missing. */
  @Test
  void snakeCaseKeys_areListedAsSentAndIgnored_andEveryFieldAsNotSent() {
    String line =
        ValidationInputLog.describe(
            bytes(
                "{\"user_id\":\"3f2b8c1e-aaaa-bbbb-cccc-000000000000\",\"service_group_id\":\"g\","
                    + "\"vehicle_id\":\"v\",\"lat\":11.5564,\"lng\":104.9282}"),
            CreateSosRequest.class,
            errors("userId", "must not be null", "latitude", "must not be null"));

    assertThat(line)
        .isEqualTo(
            "CreateSosRequest"
                + " sent=[user_id, service_group_id, vehicle_id, lat, lng]"
                + " ignored=[user_id, service_group_id, vehicle_id, lat, lng]"
                + " notSent=[userId, serviceGroupId, description, latitude, longitude, vehicleId,"
                + " broadcastRadiusKm]"
                + " errors={userId=must not be null, latitude=must not be null}");
  }

  /** A field sent but invalid is in errors and not in notSent; optional fields left out are. */
  @Test
  void sentButInvalid_isTellableFromNotSent() {
    String line =
        ValidationInputLog.describe(
            bytes(
                "{\"userId\":\"3f2b8c1e-aaaa-bbbb-cccc-000000000000\",\"serviceGroupId\":\"\","
                    + "\"latitude\":20.5,\"vehicleId\":\"v\"}"),
            CreateSosRequest.class,
            errors(
                "serviceGroupId", "must not be blank",
                "latitude", "must be less than or equal to 14.69",
                "longitude", "must not be null"));

    assertThat(line)
        .contains(" sent=[userId, serviceGroupId, latitude, vehicleId]")
        .contains(" ignored=[]")
        .contains(" notSent=[description, longitude, broadcastRadiusKm]")
        .contains("latitude=must be less than or equal to 14.69");
  }

  @Test
  void valuesAreNeverLogged_onlyKeyNames() {
    String line =
        ValidationInputLog.describe(
            bytes(
                "{\"userId\":\"3f2b8c1e-aaaa-bbbb-cccc-000000000000\",\"latitude\":11.5564,"
                    + "\"description\":\"my phone is 012 345 678\"}"),
            CreateSosRequest.class,
            errors("vehicleId", "must not be blank"));

    assertThat(line)
        .doesNotContain("3f2b8c1e")
        .doesNotContain("11.5564")
        .doesNotContain("012 345 678");
  }

  @Test
  void noCapturedBody_saysSentUnknown() {
    String line =
        ValidationInputLog.describe(
            null, CreateSosRequest.class, errors("userId", "must not be null"));

    assertThat(line).isEqualTo("CreateSosRequest sent=unknown errors={userId=must not be null}");
  }

  @Test
  void bodyThatIsNotAJsonObject_saysSentUnknown() {
    assertThat(ValidationInputLog.describe(bytes("[1,2]"), CreateSosRequest.class, Map.of()))
        .contains("sent=unknown");
    assertThat(ValidationInputLog.describe(bytes("not json"), CreateSosRequest.class, Map.of()))
        .contains("sent=unknown");
  }

  @Test
  void nonRecordType_listsSentKeys_withoutIgnoredOrNotSent() {
    String line = ValidationInputLog.describe(bytes("{\"a\":1}"), Object.class, Map.of());

    assertThat(line).isEqualTo("Object sent=[a] errors={}");
  }

  /** Key names come from the client: one key must not be able to forge or flood log lines. */
  @Test
  void clientKeys_areStrippedOfControlCharacters_andBounded() {
    StringBuilder many = new StringBuilder("{\"bad\\nkey\":1,\"" + "k".repeat(200) + "\":1");
    for (int i = 0; i < 60; i++) {
      many.append(",\"f").append(i).append("\":1");
    }
    String line =
        ValidationInputLog.describe(bytes(many.append('}').toString()), Object.class, Map.of());

    assertThat(line)
        .doesNotContain("\n")
        .contains("bad?key")
        .contains("k".repeat(64) + "...")
        .doesNotContain("k".repeat(65))
        .contains("+12 more");
  }

  @Test
  void supports_onlyValidatedBodies() throws Exception {
    assertThat(advice.supports(param("validated"), CreateSosRequest.class, null)).isTrue();
    assertThat(advice.supports(param("notValidated"), CreateSosRequest.class, null)).isFalse();
  }

  /** The body is read once here, so the copy handed on must be identical, and kept. */
  @Test
  void beforeBodyRead_passesTheSameBytesOn_andKeepsThemOnTheRequest() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/sos");
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    byte[] body = bytes("{\"userId\":\"x\"}");
    MockHttpInputMessage input = new MockHttpInputMessage(body);
    input.getHeaders().add("Content-Type", "application/json");

    HttpInputMessage passedOn =
        advice.beforeBodyRead(
            input,
            param("validated"),
            CreateSosRequest.class,
            JacksonJsonHttpMessageConverter.class);

    assertThat(passedOn.getBody().readAllBytes()).isEqualTo(body);
    assertThat(passedOn.getHeaders().getFirst("Content-Type")).isEqualTo("application/json");
    assertThat(ValidationInputLog.capturedBody(request)).isEqualTo(body);
  }

  @Test
  void beforeBodyRead_outsideARequest_stillPassesTheBytesOn() throws Exception {
    byte[] body = bytes("{\"userId\":\"x\"}");

    HttpInputMessage passedOn =
        advice.beforeBodyRead(
            new MockHttpInputMessage(body),
            param("validated"),
            CreateSosRequest.class,
            JacksonJsonHttpMessageConverter.class);

    assertThat(passedOn.getBody().readAllBytes()).isEqualTo(body);
  }

  @Test
  void emptyBody_saysSentUnknown() {
    assertThat(ValidationInputLog.describe(new byte[0], CreateSosRequest.class, errors()))
        .startsWith("CreateSosRequest sent=unknown");
  }

  @Test
  void capturedBody_isNull_whenNothingWasKept() {
    assertThat(ValidationInputLog.capturedBody(new MockHttpServletRequest())).isNull();
  }

  private static byte[] bytes(String s) {
    return s.getBytes(UTF_8);
  }

  private static Map<String, String> errors(String... fieldThenMessage) {
    Map<String, String> errors = new LinkedHashMap<>();
    for (int i = 0; i < fieldThenMessage.length; i += 2) {
      errors.put(fieldThenMessage[i], fieldThenMessage[i + 1]);
    }
    return errors;
  }

  private static MethodParameter param(String method) throws Exception {
    Method m = ValidationInputLogTest.class.getDeclaredMethod(method, CreateSosRequest.class);
    return new MethodParameter(m, 0);
  }

  @SuppressWarnings("unused")
  private void validated(@Valid @RequestBody CreateSosRequest request) {}

  @SuppressWarnings("unused")
  private void notValidated(@RequestBody CreateSosRequest request) {}
}
