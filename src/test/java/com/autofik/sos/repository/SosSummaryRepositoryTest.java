package com.autofik.sos.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.autofik.sos.domain.entity.BidSos;
import com.autofik.sos.domain.entity.Mechanic;
import com.autofik.sos.domain.entity.MechanicRate;
import com.autofik.sos.domain.entity.SosOffer;
import com.autofik.sos.domain.entity.SosRequest;
import com.autofik.sos.domain.entity.User;
import com.autofik.sos.domain.enums.BidStatus;
import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.repository.projection.CustomerRecentSosRow;
import com.autofik.sos.repository.projection.CustomerRequestStats;
import com.autofik.sos.repository.projection.MechanicJobStats;
import com.autofik.sos.repository.projection.OfferStats;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

class SosSummaryRepositoryTest extends RepositoryTestBase {

  @Autowired MechanicRepository mechanicRepository;
  @Autowired BidSosRepository bidSosRepository;
  @Autowired SosOfferRepository sosOfferRepository;
  @Autowired SosRequestRepository sosRequestRepository;

  @Test
  void mechanicAggregatesAndRecentJobs_computeRollupsAndOfferRates() {
    User customer = user();
    Mechanic mech = mechanic(LAT, LNG, null, "TOW");
    em.persistAndFlush(
        MechanicRate.builder()
            .mechanic(mech)
            .ratingAvg(new BigDecimal("4.90"))
            .ratingCount(3)
            .build());
    em.clear();

    LocalDateTime todayStart = LocalDateTime.of(2026, 12, 1, 0, 0);
    LocalDateTime tomorrowStart = todayStart.plusDays(1);
    LocalDateTime yesterdayStart = todayStart.minusDays(1);
    LocalDateTime now = LocalDateTime.of(2026, 12, 1, 12, 0);

    // Completed today
    SosRequest todaySos = sos(customer, SosStatus.COMPLETED, "TOW", LAT, LNG);
    todaySos.setJobCompletedAt(todayStart.plusHours(9));
    em.persistAndFlush(todaySos);
    em.persistAndFlush(
        BidSos.builder()
            .price(new BigDecimal("8.50"))
            .status(BidStatus.ACCEPTED)
            .sosRequest(todaySos)
            .mechanic(mech)
            .respondedAt(todayStart.plusHours(8))
            .build());

    // Completed yesterday
    SosRequest yesterdaySos = sos(customer, SosStatus.COMPLETED, "BATTERY", LAT, LNG);
    yesterdaySos.setJobCompletedAt(yesterdayStart.plusHours(16));
    em.persistAndFlush(yesterdaySos);
    em.persistAndFlush(
        BidSos.builder()
            .price(new BigDecimal("12.00"))
            .status(BidStatus.ACCEPTED)
            .sosRequest(yesterdaySos)
            .mechanic(mech)
            .respondedAt(yesterdayStart.plusHours(15))
            .build());

    // Active job
    SosRequest activeSos = sos(customer, SosStatus.ON_THE_WAY, "TOW", LAT, LNG);
    em.persistAndFlush(
        BidSos.builder()
            .price(new BigDecimal("15.00"))
            .status(BidStatus.ACCEPTED)
            .sosRequest(activeSos)
            .mechanic(mech)
            .respondedAt(now.minusMinutes(5))
            .build());

    // Offers: 1 responded, 1 ignored expired, 1 still-open unbid (excluded)
    em.persistAndFlush(
        SosOffer.builder()
            .id(UUID.randomUUID())
            .sosId(todaySos.getSosId())
            .mechanicId(mech.getMechanicId())
            .offeredAt(todayStart.plusHours(7))
            .bidAt(todayStart.plusHours(7).plusMinutes(1))
            .build());

    SosRequest expiredUnbid = sos(customer, SosStatus.EXPIRED, "TOW", LAT, LNG);
    em.persistAndFlush(
        SosOffer.builder()
            .id(UUID.randomUUID())
            .sosId(expiredUnbid.getSosId())
            .mechanicId(mech.getMechanicId())
            .offeredAt(yesterdayStart)
            .build());

    SosRequest openUnbid = sos(customer, SosStatus.PENDING, "TOW", LAT, LNG);
    openUnbid.setBiddingExpiresAt(now.plusMinutes(5));
    em.persistAndFlush(openUnbid);
    em.persistAndFlush(
        SosOffer.builder()
            .id(UUID.randomUUID())
            .sosId(openUnbid.getSosId())
            .mechanicId(mech.getMechanicId())
            .offeredAt(now.minusMinutes(1))
            .build());

    assertThat(mechanicRepository.findWithRateById(mech.getMechanicId()))
        .isPresent()
        .get()
        .satisfies(m -> assertThat(m.getRate().getRatingAvg()).isEqualByComparingTo("4.90"));

    MechanicJobStats stats =
        bidSosRepository.aggregateCompletedJobs(
            mech.getMechanicId(), todayStart, tomorrowStart, yesterdayStart);
    assertThat(stats.todayEarnings()).isEqualByComparingTo("8.50");
    assertThat(stats.yesterdayEarnings()).isEqualByComparingTo("12.00");
    assertThat(stats.totalEarnings()).isEqualByComparingTo("20.50");
    assertThat(stats.todayCompletedJobs()).isEqualTo(1L);
    assertThat(stats.totalCompletedJobs()).isEqualTo(2L);

    OfferStats offerStats = sosOfferRepository.aggregateOfferStats(mech.getMechanicId(), now);
    assertThat(offerStats.totalOffers()).isEqualTo(2L);
    assertThat(offerStats.respondedOffers()).isEqualTo(1L);

    List<BidSos> recent =
        bidSosRepository
            .findJobsByMechanic(mech.getMechanicId(), SosStatus.COMPLETED, PageRequest.of(0, 5))
            .getContent();
    assertThat(recent).hasSize(2);
    assertThat(recent.get(0).getSosRequest().getSosId()).isEqualTo(todaySos.getSosId());

    List<BidSos> active =
        bidSosRepository.findActiveJobsWithSos(
            mech.getMechanicId(), BidSosRepository.ACTIVE_JOB_STATUSES, PageRequest.of(0, 1));
    assertThat(active).hasSize(1);
    assertThat(active.get(0).getSosRequest().getSosId()).isEqualTo(activeSos.getSosId());
  }

  @Test
  void customerAggregatesAndRecentRows_computeSpendFeedbackAndActiveTicket() {
    User customer = user();
    Mechanic mech = mechanic(LAT, LNG, null, "TOW");

    LocalDateTime monthStart = LocalDateTime.of(2026, 12, 1, 0, 0);

    SosRequest completedThisMonth = sos(customer, SosStatus.COMPLETED, "TOW", LAT, LNG);
    completedThisMonth.setJobCompletedAt(monthStart.plusDays(1));
    em.persistAndFlush(completedThisMonth);
    em.persistAndFlush(
        BidSos.builder()
            .price(new BigDecimal("18.00"))
            .status(BidStatus.ACCEPTED)
            .sosRequest(completedThisMonth)
            .mechanic(mech)
            .respondedAt(monthStart.plusDays(1))
            .build());
    // Rejected bid must not multiply rows or spend
    Mechanic otherMech = mechanic(LAT, LNG, null, "TOW");
    em.persistAndFlush(
        BidSos.builder()
            .price(new BigDecimal("99.00"))
            .status(BidStatus.REJECTED)
            .sosRequest(completedThisMonth)
            .mechanic(otherMech)
            .respondedAt(monthStart.plusDays(1))
            .build());

    SosRequest cancelled = sos(customer, SosStatus.CANCELLED, "BATTERY", LAT, LNG);
    SosRequest pending = sos(customer, SosStatus.PENDING, "FUEL", LAT, LNG);

    CustomerRequestStats stats =
        sosRequestRepository.aggregateCustomerStats(customer.getUserId(), monthStart);
    assertThat(stats.totalRequests()).isEqualTo(3L);
    assertThat(stats.completedRequests()).isEqualTo(1L);
    assertThat(stats.cancelledRequests()).isEqualTo(1L);
    assertThat(stats.expiredRequests()).isEqualTo(0L);
    assertThat(stats.totalSpent()).isEqualByComparingTo("18.00");
    assertThat(stats.thisMonthSpent()).isEqualByComparingTo("18.00");

    assertThat(
            sosRequestRepository.findFirstByUserUserIdAndStatusInOrderByCreatedAtDesc(
                customer.getUserId(), List.of(SosStatus.PENDING, SosStatus.ACCEPTED)))
        .isPresent()
        .get()
        .extracting(SosRequest::getSosId)
        .isEqualTo(pending.getSosId());

    List<CustomerRecentSosRow> recent =
        sosRequestRepository.findRecentByUser(customer.getUserId(), PageRequest.of(0, 5));
    assertThat(recent).hasSize(3);
    CustomerRecentSosRow completedRow =
        recent.stream()
            .filter(r -> r.sosId().equals(completedThisMonth.getSosId()))
            .findFirst()
            .orElseThrow();
    assertThat(completedRow.price()).isEqualByComparingTo("18.00");
    assertThat(completedRow.mechanicId()).isEqualTo(mech.getMechanicId());

    CustomerRecentSosRow cancelledRow =
        recent.stream()
            .filter(r -> r.sosId().equals(cancelled.getSosId()))
            .findFirst()
            .orElseThrow();
    assertThat(cancelledRow.price()).isNull();
    assertThat(cancelledRow.mechanicId()).isNull();
  }
}
