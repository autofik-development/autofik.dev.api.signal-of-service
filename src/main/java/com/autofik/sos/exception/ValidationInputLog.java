package com.autofik.sos.exception;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.validation.annotation.ValidationAnnotationUtils;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps the raw body of every validated request body ({@code @Valid @RequestBody}), so that when
 * validation fails {@link GlobalExceptionHandler} can log which fields the client sent and which it
 * left out.
 *
 * <p>The 400 body alone cannot tell a field that was never sent from one sent under the wrong name:
 * Jackson ignores keys it does not know, so a client sending {@code user_id} where the API reads
 * {@code userId} sees every field reported as missing. The log line names the keys that arrived.
 *
 * <p>Only key names are logged, never values: these bodies carry user ids and live coordinates.
 */
@ControllerAdvice
public class ValidationInputLog extends RequestBodyAdviceAdapter {

  private static final String BODY_ATTRIBUTE = ValidationInputLog.class.getName() + ".body";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  // Key names come from the client: bound how much of them reaches a log line.
  private static final int MAX_KEYS = 50;
  private static final int MAX_KEY_LENGTH = 64;

  /** Only bodies that are validated: no other body can produce a validation failure. */
  @Override
  public boolean supports(
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType) {
    for (Annotation annotation : parameter.getParameterAnnotations()) {
      if (ValidationAnnotationUtils.determineValidationHints(annotation) != null) {
        return true;
      }
    }
    return false;
  }

  /** Reads the body once, keeps the bytes on the request, and hands Jackson an identical copy. */
  @Override
  public HttpInputMessage beforeBodyRead(
      HttpInputMessage input,
      MethodParameter parameter,
      Type targetType,
      Class<? extends HttpMessageConverter<?>> converterType)
      throws IOException {
    byte[] body = input.getBody().readAllBytes();
    RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
    if (attributes != null) {
      attributes.setAttribute(BODY_ATTRIBUTE, body, RequestAttributes.SCOPE_REQUEST);
    }
    return new HttpInputMessage() {
      @Override
      public InputStream getBody() {
        return new ByteArrayInputStream(body);
      }

      @Override
      public HttpHeaders getHeaders() {
        return input.getHeaders();
      }
    };
  }

  /** The body kept by {@link #beforeBodyRead}, or null when none was kept for this request. */
  static byte[] capturedBody(HttpServletRequest request) {
    return request.getAttribute(BODY_ATTRIBUTE) instanceof byte[] body ? body : null;
  }

  /**
   * One line naming what the client sent and did not send, for example:
   *
   * <pre>
   * CreateSosRequest sent=[user_id, latitude] ignored=[user_id]
   *     notSent=[userId, serviceGroupId, description, longitude, vehicleId, broadcastRadiusKm]
   *     errors={userId=must not be null, ...}
   * </pre>
   *
   * <ul>
   *   <li>{@code sent}: the top-level keys in the body, or {@code unknown} when there is no JSON
   *       object to read them from.
   *   <li>{@code ignored}: keys sent that are not a field of the request, so Jackson dropped them.
   *   <li>{@code notSent}: fields of the request, required or optional, that the body did not have.
   *   <li>{@code errors}: each field that failed validation and why. A field sent as null or blank
   *       is here but not in {@code notSent}.
   * </ul>
   *
   * {@code ignored} and {@code notSent} are given only for a record type: its components are its
   * JSON field names.
   */
  static String describe(byte[] body, Class<?> type, Map<String, String> errors) {
    StringBuilder line = new StringBuilder(type.getSimpleName());
    Collection<String> sent = topLevelKeys(body);
    if (sent == null) {
      line.append(" sent=unknown");
    } else {
      line.append(" sent=").append(forLog(sent));
      List<String> fields = recordFields(type);
      if (fields != null) {
        line.append(" ignored=")
            .append(forLog(sent.stream().filter(key -> !fields.contains(key)).toList()))
            .append(" notSent=")
            .append(fields.stream().filter(field -> !sent.contains(field)).toList());
      }
    }
    return line.append(" errors=").append(errors).toString();
  }

  private static Collection<String> topLevelKeys(byte[] body) {
    if (body == null) {
      return null;
    }
    try {
      JsonNode node = JSON.readTree(body);
      return node != null && node.isObject() ? node.propertyNames() : null;
    } catch (JacksonException e) {
      return null;
    }
  }

  private static List<String> recordFields(Class<?> type) {
    if (!type.isRecord()) {
      return null;
    }
    return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList();
  }

  /** Client-chosen key names, made safe for one log line: no control characters, bounded size. */
  private static List<String> forLog(Collection<String> keys) {
    List<String> safe = new ArrayList<>();
    for (String key : keys) {
      if (safe.size() == MAX_KEYS) {
        safe.add("+" + (keys.size() - MAX_KEYS) + " more");
        break;
      }
      String clean = key.replaceAll("\\p{Cntrl}", "?");
      safe.add(
          clean.length() > MAX_KEY_LENGTH ? clean.substring(0, MAX_KEY_LENGTH) + "..." : clean);
    }
    return safe;
  }
}
