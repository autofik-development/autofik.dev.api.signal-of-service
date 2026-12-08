package com.autofik.sos.dto.external;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Response payload from Medusa's {@code GET /store/app-version} endpoint.
 *
 * <p>{@code app_release == 1} indicates a store release/review window where SOS billing checks and
 * token charges are skipped; {@code app_release == 0} enables billing.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MedusaAppVersionResponse(String status, Data data) {

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Data(
      @JsonProperty("is_update") Integer isUpdate,
      App app,
      @JsonProperty("force_update") Integer forceUpdate) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record App(Platform ios, Platform android) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Platform(
      String version,
      @JsonProperty("in_review") String inReview,
      @JsonProperty("app_release") Integer appRelease) {}
}
