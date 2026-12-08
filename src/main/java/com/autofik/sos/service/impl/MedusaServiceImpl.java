package com.autofik.sos.service.impl;

import com.autofik.sos.config.MedusaConfig;
import com.autofik.sos.config.TracingConfig;
import com.autofik.sos.dto.external.MedusaAppVersionResponse;
import com.autofik.sos.dto.external.MedusaServiceGroupResponse;
import com.autofik.sos.exception.ServiceUnavailableException;
import com.autofik.sos.service.MedusaService;
import io.micrometer.observation.ObservationRegistry;
import jakarta.persistence.EntityNotFoundException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * Production implementation of {@link MedusaService} utilizing Spring's modern {@link RestClient}
 * to communicate synchronously with the external Medusa API.
 */
@Service
@Slf4j
public class MedusaServiceImpl implements MedusaService {

  static final String APP_VERSION_PATH = "/store/app-version";

  /** Pre-configured, thread-safe HTTP client instance for executing admin requests to Medusa. */
  private final RestClient restClient;

  /** Pre-configured HTTP client for public store endpoints that do not require X-Service-Key. */
  private final RestClient storeRestClient;

  /** Unobserved; for tests that build the client by hand. */
  public MedusaServiceImpl(MedusaConfig config) {
    this(config, ObservationRegistry.NOOP);
  }

  /**
   * Constructs a new {@code MedusaServiceImpl} and initializes the underlying HTTP client wrapper
   * using the base configurations provided by {@link MedusaConfig}.
   *
   * @param config The injected configuration properties containing base URLs and API keys.
   * @param observationRegistry records a client span per call and puts the trace context on it
   */
  @Autowired
  public MedusaServiceImpl(MedusaConfig config, ObservationRegistry observationRegistry) {
    // Without timeouts a hung Medusa holds the caller's request thread, and SOS create waits on it.
    JdkClientHttpRequestFactory requestFactory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(config.getConnectTimeoutMs()))
                .build());
    requestFactory.setReadTimeout(Duration.ofMillis(config.getReadTimeoutMs()));
    this.restClient =
        RestClient.builder()
            .requestFactory(requestFactory)
            .baseUrl(config.getBaseUrl())
            .defaultHeader("X-Service-Key", config.getPublicKey())
            // An http.client.requests span under the SOS create that waits on it, and traceparent
            // on the request. The registry rather than Boot's RestClient.Builder, which this
            // module does not have, so the JDK factory and timeouts above stay. No header is
            // recorded (the service key stays off the span), and the URL loses its query.
            .observationRegistry(observationRegistry)
            .observationConvention(new TracingConfig.QuerylessClientRequestConvention())
            .build();
    this.storeRestClient =
        RestClient.builder()
            .requestFactory(requestFactory)
            .baseUrl(config.getBaseUrl())
            .observationRegistry(observationRegistry)
            .observationConvention(new TracingConfig.QuerylessClientRequestConvention())
            .build();
  }

  /**
   * Resolves the key and skill tags of a service group from the admin internal endpoint.
   *
   * <p>This method handles external HTTP 404 statuses as explicit resource misses, translating them
   * into standard persistence layer exceptions for downstream uniformity.
   *
   * @param serviceGroupId The unique structural ID of the service group within Medusa.
   * @return The functional identifier key mapped to the targeted group.
   * @throws EntityNotFoundException If Medusa returns an empty body or an explicit HTTP 404 Status.
   * @throws IllegalStateException If a connection timeout, bad handshake, or server error occurs.
   */
  @Override
  public ServiceGroup resolveServiceGroup(String serviceGroupId) {
    try {
      MedusaServiceGroupResponse response =
          restClient
              .get()
              .uri("/api/admin/internal/service-groups/{id}", serviceGroupId)
              .retrieve()
              .body(MedusaServiceGroupResponse.class);

      // Catch cases where the request completes successfully but payload structures are missing
      if (response == null || response.serviceGroup() == null) {
        throw new EntityNotFoundException("Service group not found: " + serviceGroupId);
      }

      String key = MechanicServiceImpl.normalizeTag(response.serviceGroup().key());
      if (key == null) {
        throw new EntityNotFoundException("Service group has no key: " + serviceGroupId);
      }
      List<MedusaServiceGroupResponse.SkillTag> raw = response.serviceGroup().skillTags();
      String[] tags =
          raw == null
              ? new String[0]
              : MechanicServiceImpl.normalizeTags(
                  raw.stream().filter(Objects::nonNull).map(t -> t.name()).toList());
      // No tags configured: match on the key alone rather than offering the SOS to every mechanic.
      return new ServiceGroup(
          key,
          tags.length == 0 ? List.of(key) : List.of(tags),
          Boolean.TRUE.equals(response.serviceGroup().matchAllSkills()));
    } catch (HttpClientErrorException.NotFound e) {
      // Explicit 404 from external API map nicely to domestic entity misses
      throw new EntityNotFoundException("Service group not found: " + serviceGroupId);
    } catch (EntityNotFoundException e) {
      // Propagating native missing-record exceptions upwards cleanly
      throw e;
    } catch (Exception e) {
      // Log full network errors or timeouts locally before wrapping in an immutable bubble
      log.error(
          "Failed to fetch service group '{}' from Medusa: {}", serviceGroupId, e.getMessage());
      throw new ServiceUnavailableException("Unable to reach Medusa to validate service group");
    }
  }

  @Override
  public AppReleaseStatus fetchAppVersion() {
    try {
      MedusaAppVersionResponse response =
          storeRestClient
              .get()
              .uri(APP_VERSION_PATH)
              .retrieve()
              .body(MedusaAppVersionResponse.class);
      if (response == null || response.data() == null || response.data().app() == null) {
        log.error("Medusa app-version answered without data.app");
        throw new ServiceUnavailableException("Unable to read app release version from Medusa");
      }
      MedusaAppVersionResponse.App app = response.data().app();
      if (app.ios() == null
          || app.ios().appRelease() == null
          || app.android() == null
          || app.android().appRelease() == null) {
        log.error("Medusa app-version answered without ios/android app_release flags");
        throw new ServiceUnavailableException("Unable to read app release version from Medusa");
      }
      return new AppReleaseStatus(app.ios().appRelease(), app.android().appRelease());
    } catch (ServiceUnavailableException e) {
      throw e;
    } catch (Exception e) {
      log.error("Failed to fetch app version from Medusa: {}", e.getMessage());
      throw new ServiceUnavailableException("Unable to reach Medusa to read app release version");
    }
  }
}
