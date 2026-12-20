package com.autofik.sos.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.autofik.sos.config.BillingConfig;
import com.autofik.sos.exception.ServiceUnavailableException;
import com.autofik.sos.service.MedusaService;
import com.autofik.sos.service.MedusaService.AppReleaseStatus;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BillingActivationServiceTest {

  private final BillingConfig config = new BillingConfig();
  private final MedusaService medusa = mock(MedusaService.class);
  private final AtomicLong nanos = new AtomicLong(0L);
  private BillingActivationService service;

  @BeforeEach
  void setUp() {
    config.setEnabled(true);
    service = new BillingActivationService(config, medusa, Duration.ofSeconds(60), nanos::get);
  }

  @Test
  void billingDisabled_returnsFalse_andNeverCallsMedusa() {
    config.setEnabled(false);

    assertThat(service.isBillingActive()).isFalse();
    verifyNoInteractions(medusa);
  }

  @Test
  void billingState_saysOffWhenDisabled_activeOrNotFromMedusa_andUnknownWhenMedusaFails() {
    config.setEnabled(false);
    assertThat(service.billingState()).contains(false);

    config.setEnabled(true);
    service.clearCache();
    when(medusa.fetchAppVersion()).thenReturn(new AppReleaseStatus(0, 0));
    assertThat(service.billingState()).contains(true);

    service.clearCache();
    when(medusa.fetchAppVersion()).thenReturn(new AppReleaseStatus(1, 0));
    assertThat(service.billingState()).contains(false);

    service.clearCache();
    when(medusa.fetchAppVersion()).thenThrow(new IllegalStateException("medusa down"));
    assertThat(service.billingState()).isEmpty();
    assertThat(service.isBillingActive()).as("old callers still fail open").isFalse();
  }

  @Test
  void bothZero_enablesBilling() {
    when(medusa.fetchAppVersion()).thenReturn(new AppReleaseStatus(0, 0));

    assertThat(service.isBillingActive()).isTrue();
  }

  @Test
  void iosOne_androidZero_skipsBilling() {
    when(medusa.fetchAppVersion()).thenReturn(new AppReleaseStatus(1, 0));

    assertThat(service.isBillingActive()).isFalse();
  }

  @Test
  void iosZero_androidOne_skipsBilling() {
    when(medusa.fetchAppVersion()).thenReturn(new AppReleaseStatus(0, 1));

    assertThat(service.isBillingActive()).isFalse();
  }

  @Test
  void bothOne_skipsBilling() {
    when(medusa.fetchAppVersion()).thenReturn(new AppReleaseStatus(1, 1));

    assertThat(service.isBillingActive()).isFalse();
  }

  @Test
  void cachesResultUntilTtlExpires() {
    when(medusa.fetchAppVersion())
        .thenReturn(new AppReleaseStatus(0, 0))
        .thenReturn(new AppReleaseStatus(1, 0));

    assertThat(service.isBillingActive()).isTrue();
    nanos.addAndGet(Duration.ofSeconds(59).toNanos());
    assertThat(service.isBillingActive()).isTrue();
    verify(medusa, times(1)).fetchAppVersion();

    nanos.addAndGet(Duration.ofSeconds(2).toNanos());
    assertThat(service.isBillingActive()).isFalse();
    verify(medusa, times(2)).fetchAppVersion();
  }

  @Test
  void medusaFailure_failsOpen_andDoesNotCacheFailure() {
    when(medusa.fetchAppVersion())
        .thenThrow(new ServiceUnavailableException("down"))
        .thenReturn(new AppReleaseStatus(0, 0));

    assertThat(service.isBillingActive()).isFalse();
    assertThat(service.isBillingActive()).isTrue();
    verify(medusa, times(2)).fetchAppVersion();
  }

  @Test
  void medusaReturnsNull_failsOpen_andDoesNotCache() {
    when(medusa.fetchAppVersion()).thenReturn(null).thenReturn(new AppReleaseStatus(0, 0));

    assertThat(service.isBillingActive()).isFalse();
    assertThat(service.isBillingActive()).isTrue();
    verify(medusa, times(2)).fetchAppVersion();
  }
}
