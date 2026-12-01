package com.autofik.sos.repository.projection;

import java.math.BigDecimal;

public record CustomerRequestStats(
    Long totalRequests,
    Long completedRequests,
    Long cancelledRequests,
    Long expiredRequests,
    BigDecimal totalSpent,
    BigDecimal thisMonthSpent) {}
