package com.autofik.sos.dto.response;

import com.autofik.sos.domain.enums.SosStatus;
import com.fasterxml.jackson.annotation.JsonFormat;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public record MechanicSosSummaryResponse(
    UUID mechanicId,
    Boolean availableStatus,
    BigDecimal todayEarnings,
    BigDecimal yesterdayEarnings,
    BigDecimal earningsChangePercent,
    BigDecimal totalEarnings,
    long todayCompletedJobs,
    long totalCompletedJobs,
    BigDecimal acceptanceRate,
    long totalOffers,
    long respondedOffers,
    UUID activeSosId,
    SosStatus activeSosStatus,
    List<RecentJobItem> recentJobs,
    long totalJobs) {

  public record RecentJobItem(
      UUID sosId,
      UUID bidId,
      String problemType,
      String locationAddress,
      Long estimatedDistanceM,
      String estimatedDistanceText,
      BigDecimal price,
      SosStatus status,
      @JsonFormat(pattern = "MMM d yyyy, h:mm:ss a", locale = "en") LocalDateTime completedAt) {}
}
