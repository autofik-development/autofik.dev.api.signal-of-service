package com.autofik.sos.service.impl;

import com.autofik.sos.config.BillingConfig;
import com.autofik.sos.service.MedusaService;
import com.autofik.sos.service.MedusaService.AppReleaseStatus;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Decides whether billing verification and token charging are currently active.
 *
 * <p>Checks the static {@code BILLING_ENABLED} kill-switch first. When enabled, fetches the iOS and
 * Android {@code app_release} flags from Medusa's {@code /store/app-version} endpoint (cached for
 * 60 seconds). Billing runs only when both platforms report {@code app_release == 0}; if either
 * platform reports {@code 1} (or any non-zero value), billing checks and token charges are skipped.
 *
 * <p>If Medusa is unreachable or returns an invalid payload, this gate fails open (skips billing)
 * so an admin-content outage does not block SOS creation or bidding, and does not cache the failure
 * so the next request retries.
 */
@Component
@Slf4j
public class BillingActivationService {

  static final Duration DEFAULT_CACHE_TTL = Duration.ofSeconds(60);
  private static final String CACHE_KEY = "app-version";

  private final BillingConfig billingConfig;
  private final MedusaService medusaService;
  private final Cache<String, AppReleaseStatus> cache;

  @Autowired
  public BillingActivationService(BillingConfig billingConfig, MedusaService medusaService) {
    this(billingConfig, medusaService, DEFAULT_CACHE_TTL, Ticker.systemTicker());
  }

  BillingActivationService(
      BillingConfig billingConfig, MedusaService medusaService, Duration cacheTtl, Ticker ticker) {
    this.billingConfig = billingConfig;
    this.medusaService = medusaService;
    this.cache =
        Caffeine.newBuilder().maximumSize(1).expireAfterWrite(cacheTtl).ticker(ticker).build();
  }

  public boolean isBillingActive() {
    if (!billingConfig.isEnabled()) {
      return false;
    }
    AppReleaseStatus status = cache.get(CACHE_KEY, key -> fetchQuietly());
    if (status == null) {
      return false;
    }
    return status.isBillingActive();
  }

  /** Clears the cached app-version entry (used in tests when flipping flags between cases). */
  public void clearCache() {
    cache.invalidateAll();
  }

  private AppReleaseStatus fetchQuietly() {
    try {
      AppReleaseStatus status = medusaService.fetchAppVersion();
      if (status == null) {
        log.warn("Medusa app-version returned null; skipping billing (fail-open)");
        return null;
      }
      return status;
    } catch (RuntimeException e) {
      log.warn(
          "Could not check Medusa app-version ({}); skipping billing (fail-open)", e.toString());
      return null;
    }
  }
}
