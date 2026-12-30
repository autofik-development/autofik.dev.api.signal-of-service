package com.autofik.sos.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.autofik.sos.domain.entity.BidSos;
import com.autofik.sos.domain.entity.Mechanic;
import com.autofik.sos.domain.entity.SosRequest;
import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.dto.response.CustomerSosSummaryResponse;
import com.autofik.sos.dto.response.MechanicSosSummaryResponse;
import com.autofik.sos.repository.BidSosRepository;
import com.autofik.sos.repository.MechanicRepository;
import com.autofik.sos.repository.SosOfferRepository;
import com.autofik.sos.repository.SosRequestRepository;
import com.autofik.sos.repository.projection.CustomerRecentSosRow;
import com.autofik.sos.repository.projection.CustomerRequestStats;
import com.autofik.sos.repository.projection.MechanicJobStats;
import com.autofik.sos.repository.projection.OfferStats;
import com.autofik.sos.service.impl.SosSummaryServiceImpl;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

class SosSummaryServiceImplTest {

  private static final ZoneId CAMBODIA = ZoneId.of("Asia/Phnom_Penh");
  // 2026-12-01T10:30:00+07:00
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.parse("2026-12-01T03:30:00Z"), CAMBODIA);

  private final MechanicRepository mechanicRepository = mock(MechanicRepository.class);
  private final BidSosRepository bidSosRepository = mock(BidSosRepository.class);
  private final SosRequestRepository sosRequestRepository = mock(SosRequestRepository.class);
  private final SosOfferRepository sosOfferRepository = mock(SosOfferRepository.class);

  private final SosSummaryServiceImpl service =
      new SosSummaryServiceImpl(
          mechanicRepository,
          bidSosRepository,
          sosRequestRepository,
          sosOfferRepository,
          FIXED_CLOCK);

  private final UUID mechanicId = UUID.randomUUID();
  private final UUID userId = UUID.randomUUID();

  @Test
  void mechanicSummary_returnsFullSosSnapshot() {
    Mechanic mechanic =
        Mechanic.builder()
            .mechanicId(mechanicId)
            .fullName("SUOS REACH")
            .availableStatus(true)
            .build();
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));

    LocalDateTime todayStart = LocalDateTime.of(2026, 12, 1, 0, 0);
    LocalDateTime tomorrowStart = LocalDateTime.of(2026, 12, 2, 0, 0);
    LocalDateTime yesterdayStart = LocalDateTime.of(2026, 11, 30, 0, 0);
    LocalDateTime now = LocalDateTime.of(2026, 12, 1, 10, 30);

    when(bidSosRepository.aggregateCompletedJobs(
            mechanicId, todayStart, tomorrowStart, yesterdayStart))
        .thenReturn(
            new MechanicJobStats(
                new BigDecimal("48.50"),
                new BigDecimal("43.30"),
                new BigDecimal("312.75"),
                5L,
                42L));
    when(sosOfferRepository.aggregateOfferStats(mechanicId, now))
        .thenReturn(new OfferStats(20L, 19L));

    UUID activeSosId = UUID.randomUUID();
    SosRequest activeSos =
        SosRequest.builder().sosId(activeSosId).status(SosStatus.ON_THE_WAY).build();
    when(bidSosRepository.findActiveJobsWithSos(
            mechanicId, BidSosRepository.ACTIVE_JOB_STATUSES, PageRequest.of(0, 1)))
        .thenReturn(
            List.of(BidSos.builder().bidId(UUID.randomUUID()).sosRequest(activeSos).build()));

    UUID recentSos1Id = UUID.randomUUID();
    UUID recentBid1Id = UUID.randomUUID();
    LocalDateTime completed1 = LocalDateTime.of(2026, 12, 1, 9, 41);
    SosRequest recentSos1 =
        SosRequest.builder()
            .sosId(recentSos1Id)
            .problemType("FLAT_TIRE")
            .locationAddress("Toul Kork")
            .status(SosStatus.COMPLETED)
            .jobCompletedAt(completed1)
            .build();
    BidSos recentBid1 =
        BidSos.builder()
            .bidId(recentBid1Id)
            .price(new BigDecimal("8.0"))
            .estimatedDistanceM(800L)
            .estimatedDistanceText("0.8 km")
            .sosRequest(recentSos1)
            .build();

    UUID recentSos2Id = UUID.randomUUID();
    UUID recentBid2Id = UUID.randomUUID();
    LocalDateTime updated2 = LocalDateTime.of(2026, 12, 1, 8, 30);
    SosRequest recentSos2 =
        SosRequest.builder()
            .sosId(recentSos2Id)
            .problemType("BATTERY")
            .locationAddress("BKK1")
            .status(SosStatus.COMPLETED)
            .updatedAt(updated2)
            .build();
    BidSos recentBid2 =
        BidSos.builder()
            .bidId(recentBid2Id)
            .price(new BigDecimal("5.00"))
            .estimatedDistanceM(1400L)
            .estimatedDistanceText("1.4 km")
            .sosRequest(recentSos2)
            .build();

    when(bidSosRepository.findJobsByMechanic(mechanicId, null, PageRequest.of(0, 5)))
        .thenReturn(new PageImpl<>(List.of(recentBid1, recentBid2), PageRequest.of(0, 5), 2));

    MechanicSosSummaryResponse res = service.getMechanicSummary(mechanicId, null, 0, 5);

    assertThat(res.mechanicId()).isEqualTo(mechanicId);
    assertThat(res.availableStatus()).isTrue();
    assertThat(res.todayEarnings()).isEqualByComparingTo("48.50");
    assertThat(res.yesterdayEarnings()).isEqualByComparingTo("43.30");
    assertThat(res.earningsChangePercent()).isEqualByComparingTo("12.0");
    assertThat(res.totalEarnings()).isEqualByComparingTo("312.75");
    assertThat(res.todayCompletedJobs()).isEqualTo(5L);
    assertThat(res.totalCompletedJobs()).isEqualTo(42L);
    assertThat(res.acceptanceRate()).isEqualByComparingTo("95.0");
    assertThat(res.totalOffers()).isEqualTo(20L);
    assertThat(res.respondedOffers()).isEqualTo(19L);
    assertThat(res.activeSosId()).isEqualTo(activeSosId);
    assertThat(res.activeSosStatus()).isEqualTo(SosStatus.ON_THE_WAY);
    assertThat(res.recentJobs()).hasSize(2);
    assertThat(res.totalJobs()).isEqualTo(2L);
    assertThat(res.recentJobs().get(0).price()).isEqualByComparingTo("8.00");
    assertThat(res.recentJobs().get(0).completedAt()).isEqualTo(completed1);
    assertThat(res.recentJobs().get(1).completedAt()).isEqualTo(updated2);
  }

  @Test
  void mechanicSummary_handlesZeroBaselinesAndEmptyOffers() {
    Mechanic mechanic =
        Mechanic.builder()
            .mechanicId(mechanicId)
            .fullName("New Mechanic")
            .availableStatus(false)
            .build();
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.of(mechanic));
    when(bidSosRepository.aggregateCompletedJobs(eq(mechanicId), any(), any(), any()))
        .thenReturn(
            new MechanicJobStats(new BigDecimal("15.00"), null, new BigDecimal("15.00"), 1L, 1L));
    when(sosOfferRepository.aggregateOfferStats(eq(mechanicId), any()))
        .thenReturn(new OfferStats(0L, 0L));
    when(bidSosRepository.findActiveJobsWithSos(eq(mechanicId), any(), any()))
        .thenReturn(List.of());
    when(bidSosRepository.findJobsByMechanic(eq(mechanicId), any(), any()))
        .thenReturn(Page.empty());

    MechanicSosSummaryResponse first = service.getMechanicSummary(mechanicId, null, 0, 5);
    assertThat(first.earningsChangePercent()).isNull();
    assertThat(first.yesterdayEarnings()).isEqualByComparingTo("0.00");
    assertThat(first.acceptanceRate()).isNull();

    when(bidSosRepository.aggregateCompletedJobs(eq(mechanicId), any(), any(), any()))
        .thenReturn(new MechanicJobStats(null, null, null, 0L, 0L));
    MechanicSosSummaryResponse bothZero = service.getMechanicSummary(mechanicId, null, 0, 5);
    assertThat(bothZero.earningsChangePercent()).isEqualByComparingTo("0.0");

    when(bidSosRepository.aggregateCompletedJobs(eq(mechanicId), any(), any(), any()))
        .thenReturn(
            new MechanicJobStats(
                new BigDecimal("10.00"), new BigDecimal("20.00"), new BigDecimal("30.00"), 1L, 2L));
    MechanicSosSummaryResponse negative = service.getMechanicSummary(mechanicId, null, 0, 5);
    assertThat(negative.earningsChangePercent()).isEqualByComparingTo("-50.0");
  }

  @Test
  void mechanicSummary_newSsoMechanicWithNoLocalRowReturnsZeroed200Stats() {
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.empty());
    when(sosOfferRepository.aggregateOfferStats(eq(mechanicId), any()))
        .thenReturn(new OfferStats(0L, 0L));

    MechanicSosSummaryResponse res = service.getMechanicSummary(mechanicId, null, 0, 5);

    assertThat(res.mechanicId()).isEqualTo(mechanicId);
    assertThat(res.availableStatus()).isFalse();
    assertThat(res.todayEarnings()).isEqualByComparingTo("0.00");
    assertThat(res.yesterdayEarnings()).isEqualByComparingTo("0.00");
    assertThat(res.earningsChangePercent()).isEqualByComparingTo("0.0");
    assertThat(res.totalEarnings()).isEqualByComparingTo("0.00");
    assertThat(res.todayCompletedJobs()).isZero();
    assertThat(res.totalCompletedJobs()).isZero();
    assertThat(res.acceptanceRate()).isNull();
    assertThat(res.activeSosId()).isNull();
    assertThat(res.activeSosStatus()).isNull();
    assertThat(res.recentJobs()).isEmpty();
    verifyNoInteractions(bidSosRepository);
  }

  @Test
  void customerSummary_returnsRollupActiveSosAndRecentItems() {
    LocalDateTime monthStart = LocalDateTime.of(2026, 12, 1, 0, 0);
    when(sosRequestRepository.aggregateCustomerStats(userId, monthStart))
        .thenReturn(
            new CustomerRequestStats(
                7L, 4L, 1L, 1L, new BigDecimal("72.5"), new BigDecimal("25.00")));

    UUID activeSosId = UUID.randomUUID();
    when(sosRequestRepository.findFirstByUserUserIdAndStatusInOrderByCreatedAtDesc(
            eq(userId), any()))
        .thenReturn(
            Optional.of(SosRequest.builder().sosId(activeSosId).status(SosStatus.PENDING).build()));

    UUID completedId = UUID.randomUUID();
    UUID cancelledId = UUID.randomUUID();
    LocalDateTime created1 = LocalDateTime.of(2026, 11, 29, 14, 0);
    LocalDateTime completed1 = LocalDateTime.of(2026, 11, 29, 15, 0);
    LocalDateTime created2 = LocalDateTime.of(2026, 12, 1, 9, 0);
    LocalDateTime updated2 = LocalDateTime.of(2026, 12, 1, 9, 5);

    when(sosRequestRepository.findRecentByUser(userId, PageRequest.of(0, 5)))
        .thenReturn(
            List.of(
                new CustomerRecentSosRow(
                    completedId,
                    "TOW",
                    "Russian Blvd",
                    SosStatus.COMPLETED,
                    new BigDecimal("25.0"),
                    mechanicId,
                    created1,
                    null,
                    completed1),
                new CustomerRecentSosRow(
                    cancelledId,
                    "BATTERY",
                    "BKK1",
                    SosStatus.CANCELLED,
                    null,
                    null,
                    created2,
                    null,
                    updated2)));

    CustomerSosSummaryResponse res = service.getCustomerSummary(userId, 5);

    assertThat(res.userId()).isEqualTo(userId);
    assertThat(res.totalRequests()).isEqualTo(7L);
    assertThat(res.completedRequests()).isEqualTo(4L);
    assertThat(res.cancelledRequests()).isEqualTo(1L);
    assertThat(res.expiredRequests()).isEqualTo(1L);
    assertThat(res.totalSpent()).isEqualByComparingTo("72.50");
    assertThat(res.thisMonthSpent()).isEqualByComparingTo("25.00");
    assertThat(res.activeSosId()).isEqualTo(activeSosId);
    assertThat(res.activeSosStatus()).isEqualTo(SosStatus.PENDING);
    assertThat(res.recentRequests()).hasSize(2);
    assertThat(res.recentRequests().get(0).price()).isEqualByComparingTo("25.00");
    assertThat(res.recentRequests().get(0).mechanicId()).isEqualTo(mechanicId);
    assertThat(res.recentRequests().get(0).completedAt()).isEqualTo(completed1);
    assertThat(res.recentRequests().get(1).price()).isNull();
    assertThat(res.recentRequests().get(1).completedAt()).isNull();
  }

  @Test
  void customerSummary_newSsoCustomerWithNoRequestsReturnsZeroed200Stats() {
    when(sosRequestRepository.aggregateCustomerStats(eq(userId), any())).thenReturn(null);
    when(sosRequestRepository.findFirstByUserUserIdAndStatusInOrderByCreatedAtDesc(
            eq(userId), any()))
        .thenReturn(Optional.empty());
    when(sosRequestRepository.findRecentByUser(eq(userId), any())).thenReturn(List.of());

    CustomerSosSummaryResponse res = service.getCustomerSummary(userId, 5);

    assertThat(res.userId()).isEqualTo(userId);
    assertThat(res.totalRequests()).isZero();
    assertThat(res.completedRequests()).isZero();
    assertThat(res.cancelledRequests()).isZero();
    assertThat(res.expiredRequests()).isZero();
    assertThat(res.totalSpent()).isEqualByComparingTo("0.00");
    assertThat(res.thisMonthSpent()).isEqualByComparingTo("0.00");
    assertThat(res.activeSosId()).isNull();
    assertThat(res.activeSosStatus()).isNull();
    assertThat(res.recentRequests()).isEmpty();
  }

  @Test
  void mechanicSummary_noOfferStatsRow_countsZeroOffers() {
    when(mechanicRepository.findById(mechanicId)).thenReturn(Optional.empty());
    when(sosOfferRepository.aggregateOfferStats(eq(mechanicId), any())).thenReturn(null);

    MechanicSosSummaryResponse res = service.getMechanicSummary(mechanicId, null, 0, 5);

    assertThat(res.acceptanceRate()).isNull();
  }

  @Test
  void customerSummary_completedRequest_prefersTheJobCompletedTime() {
    LocalDateTime jobCompleted = LocalDateTime.of(2026, 12, 1, 10, 0);
    when(sosRequestRepository.aggregateCustomerStats(eq(userId), any())).thenReturn(null);
    when(sosRequestRepository.findFirstByUserUserIdAndStatusInOrderByCreatedAtDesc(
            eq(userId), any()))
        .thenReturn(Optional.empty());
    when(sosRequestRepository.findRecentByUser(eq(userId), any()))
        .thenReturn(
            List.of(
                new CustomerRecentSosRow(
                    UUID.randomUUID(),
                    "TOW",
                    "BKK1",
                    SosStatus.COMPLETED,
                    null,
                    mechanicId,
                    LocalDateTime.of(2026, 12, 1, 9, 0),
                    jobCompleted,
                    LocalDateTime.of(2026, 12, 1, 11, 0))));

    CustomerSosSummaryResponse res = service.getCustomerSummary(userId, 5);

    assertThat(res.recentRequests().get(0).completedAt()).isEqualTo(jobCompleted);
  }
}
