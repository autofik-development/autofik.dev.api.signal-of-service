package com.autofik.sos.dto.response;

import com.autofik.sos.domain.enums.SosStatus;
import com.fasterxml.jackson.annotation.JsonFormat;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public record CustomerSosSummaryResponse(
    UUID userId,
    long totalRequests,
    long completedRequests,
    long cancelledRequests,
    long expiredRequests,
    BigDecimal totalSpent,
    BigDecimal thisMonthSpent,
    UUID activeSosId,
    SosStatus activeSosStatus,
    List<RecentSosItem> recentRequests) {

  public record RecentSosItem(
      UUID sosId,
      String problemType,
      String locationAddress,
      SosStatus status,
      BigDecimal price,
      UUID mechanicId,
      @JsonFormat(pattern = "MMM d yyyy, h:mm:ss a", locale = "en") LocalDateTime createdAt,
      @JsonFormat(pattern = "MMM d yyyy, h:mm:ss a", locale = "en") LocalDateTime completedAt) {}
}
