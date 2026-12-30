package com.autofik.sos.service.impl;

import com.autofik.sos.domain.entity.BidSos;
import com.autofik.sos.domain.entity.Mechanic;
import com.autofik.sos.domain.entity.SosRequest;
import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.dto.response.CustomerSosSummaryResponse;
import com.autofik.sos.dto.response.CustomerSosSummaryResponse.RecentSosItem;
import com.autofik.sos.dto.response.MechanicSosSummaryResponse;
import com.autofik.sos.dto.response.MechanicSosSummaryResponse.RecentJobItem;
import com.autofik.sos.repository.BidSosRepository;
import com.autofik.sos.repository.MechanicRepository;
import com.autofik.sos.repository.SosOfferRepository;
import com.autofik.sos.repository.SosRequestRepository;
import com.autofik.sos.repository.projection.CustomerRecentSosRow;
import com.autofik.sos.repository.projection.CustomerRequestStats;
import com.autofik.sos.repository.projection.MechanicJobStats;
import com.autofik.sos.repository.projection.OfferStats;
import com.autofik.sos.service.SosSummaryService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class SosSummaryServiceImpl implements SosSummaryService {

  private static final ZoneId CAMBODIA = ZoneId.of("Asia/Phnom_Penh");
  private static final BigDecimal ZERO_MONEY = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
  private static final BigDecimal ZERO_PERCENT = BigDecimal.ZERO.setScale(1, RoundingMode.HALF_UP);
  private static final BigDecimal ONE_HUNDRED = BigDecimal.valueOf(100);
  private static final List<SosStatus> ACTIVE_SOS_STATUSES =
      List.of(
          SosStatus.PENDING,
          SosStatus.ACCEPTED,
          SosStatus.ON_THE_WAY,
          SosStatus.ARRIVED,
          SosStatus.IN_PROGRESS);

  private final MechanicRepository mechanicRepository;
  private final BidSosRepository bidSosRepository;
  private final SosRequestRepository sosRequestRepository;
  private final SosOfferRepository sosOfferRepository;
  private final Clock clock;

  @Autowired
  public SosSummaryServiceImpl(
      MechanicRepository mechanicRepository,
      BidSosRepository bidSosRepository,
      SosRequestRepository sosRequestRepository,
      SosOfferRepository sosOfferRepository) {
    this(
        mechanicRepository,
        bidSosRepository,
        sosRequestRepository,
        sosOfferRepository,
        Clock.system(CAMBODIA));
  }

  public SosSummaryServiceImpl(
      MechanicRepository mechanicRepository,
      BidSosRepository bidSosRepository,
      SosRequestRepository sosRequestRepository,
      SosOfferRepository sosOfferRepository,
      Clock clock) {
    this.mechanicRepository = mechanicRepository;
    this.bidSosRepository = bidSosRepository;
    this.sosRequestRepository = sosRequestRepository;
    this.sosOfferRepository = sosOfferRepository;
    this.clock = clock;
  }

  @Override
  public MechanicSosSummaryResponse getMechanicSummary(
      UUID mechanicId, SosStatus status, int page, int size) {
    Optional<Mechanic> mechanicOpt = mechanicRepository.findById(mechanicId);

    LocalDate today = LocalDate.now(clock);
    LocalDateTime now = LocalDateTime.now(clock);
    LocalDateTime todayStart = today.atStartOfDay();
    LocalDateTime tomorrowStart = today.plusDays(1).atStartOfDay();
    LocalDateTime yesterdayStart = today.minusDays(1).atStartOfDay();

    MechanicJobStats jobStats = null;
    UUID activeSosId = null;
    SosStatus activeSosStatus = null;
    List<RecentJobItem> recentJobs = List.of();
    long totalJobs = 0;

    if (mechanicOpt.isPresent()) {
      jobStats =
          bidSosRepository.aggregateCompletedJobs(
              mechanicId, todayStart, tomorrowStart, yesterdayStart);

      List<BidSos> activeJobs =
          bidSosRepository.findActiveJobsWithSos(
              mechanicId, BidSosRepository.ACTIVE_JOB_STATUSES, PageRequest.of(0, 1));
      if (!activeJobs.isEmpty()) {
        SosRequest active = activeJobs.get(0).getSosRequest();
        activeSosId = active.getSosId();
        activeSosStatus = active.getStatus();
      }

      Page<BidSos> jobs =
          bidSosRepository.findJobsByMechanic(mechanicId, status, PageRequest.of(page, size));
      recentJobs = jobs.stream().map(SosSummaryServiceImpl::toRecentJobItem).toList();
      totalJobs = jobs.getTotalElements();
    }

    OfferStats offerStats = sosOfferRepository.aggregateOfferStats(mechanicId, now);

    boolean availableStatus =
        mechanicOpt.map(m -> Boolean.TRUE.equals(m.getAvailableStatus())).orElse(false);

    BigDecimal todayEarnings = money(jobStats == null ? null : jobStats.todayEarnings());
    BigDecimal yesterdayEarnings = money(jobStats == null ? null : jobStats.yesterdayEarnings());
    BigDecimal totalEarnings = money(jobStats == null ? null : jobStats.totalEarnings());
    long todayCompletedJobs = count(jobStats == null ? null : jobStats.todayCompletedJobs());
    long totalCompletedJobs = count(jobStats == null ? null : jobStats.totalCompletedJobs());

    long totalOffers = count(offerStats == null ? null : offerStats.totalOffers());
    long respondedOffers = count(offerStats == null ? null : offerStats.respondedOffers());

    return new MechanicSosSummaryResponse(
        mechanicId,
        availableStatus,
        todayEarnings,
        yesterdayEarnings,
        computeEarningsDelta(todayEarnings, yesterdayEarnings),
        totalEarnings,
        todayCompletedJobs,
        totalCompletedJobs,
        computeAcceptanceRate(totalOffers, respondedOffers),
        totalOffers,
        respondedOffers,
        activeSosId,
        activeSosStatus,
        recentJobs,
        totalJobs);
  }

  @Override
  public CustomerSosSummaryResponse getCustomerSummary(UUID userId, int recentLimit) {
    LocalDateTime monthStart = LocalDate.now(clock).withDayOfMonth(1).atStartOfDay();
    CustomerRequestStats stats = sosRequestRepository.aggregateCustomerStats(userId, monthStart);

    var activeOpt =
        sosRequestRepository.findFirstByUserUserIdAndStatusInOrderByCreatedAtDesc(
            userId, ACTIVE_SOS_STATUSES);
    UUID activeSosId = activeOpt.map(SosRequest::getSosId).orElse(null);
    SosStatus activeSosStatus = activeOpt.map(SosRequest::getStatus).orElse(null);

    List<RecentSosItem> recentRequests =
        sosRequestRepository.findRecentByUser(userId, PageRequest.of(0, recentLimit)).stream()
            .map(SosSummaryServiceImpl::toRecentSosItem)
            .toList();

    return new CustomerSosSummaryResponse(
        userId,
        count(stats == null ? null : stats.totalRequests()),
        count(stats == null ? null : stats.completedRequests()),
        count(stats == null ? null : stats.cancelledRequests()),
        count(stats == null ? null : stats.expiredRequests()),
        money(stats == null ? null : stats.totalSpent()),
        money(stats == null ? null : stats.thisMonthSpent()),
        activeSosId,
        activeSosStatus,
        recentRequests);
  }

  private static RecentJobItem toRecentJobItem(BidSos bid) {
    SosRequest sos = bid.getSosRequest();
    LocalDateTime completedAt =
        sos.getStatus() != SosStatus.COMPLETED
            ? null
            : sos.getJobCompletedAt() != null ? sos.getJobCompletedAt() : sos.getUpdatedAt();
    return new RecentJobItem(
        sos.getSosId(),
        bid.getBidId(),
        sos.getProblemType(),
        sos.getLocationAddress(),
        bid.getEstimatedDistanceM(),
        bid.getEstimatedDistanceText(),
        money(bid.getPrice()),
        sos.getStatus(),
        completedAt);
  }

  private static RecentSosItem toRecentSosItem(CustomerRecentSosRow row) {
    LocalDateTime completedAt =
        row.status() == SosStatus.COMPLETED
            ? (row.jobCompletedAt() != null ? row.jobCompletedAt() : row.updatedAt())
            : null;
    return new RecentSosItem(
        row.sosId(),
        row.problemType(),
        row.locationAddress(),
        row.status(),
        row.price() == null ? null : row.price().setScale(2, RoundingMode.HALF_UP),
        row.mechanicId(),
        row.createdAt(),
        completedAt);
  }

  private static BigDecimal money(BigDecimal value) {
    return value == null ? ZERO_MONEY : value.setScale(2, RoundingMode.HALF_UP);
  }

  private static long count(Long value) {
    return value == null ? 0L : value;
  }

  private static BigDecimal computeEarningsDelta(BigDecimal today, BigDecimal yesterday) {
    if (yesterday.compareTo(BigDecimal.ZERO) == 0) {
      return today.compareTo(BigDecimal.ZERO) == 0 ? ZERO_PERCENT : null;
    }
    return today
        .subtract(yesterday)
        .multiply(ONE_HUNDRED)
        .divide(yesterday, 1, RoundingMode.HALF_UP);
  }

  private static BigDecimal computeAcceptanceRate(long totalOffers, long respondedOffers) {
    if (totalOffers == 0) {
      return null;
    }
    return BigDecimal.valueOf(respondedOffers)
        .multiply(ONE_HUNDRED)
        .divide(BigDecimal.valueOf(totalOffers), 1, RoundingMode.HALF_UP);
  }
}
