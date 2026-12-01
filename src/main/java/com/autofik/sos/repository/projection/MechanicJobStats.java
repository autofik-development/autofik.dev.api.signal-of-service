package com.autofik.sos.repository.projection;

import java.math.BigDecimal;

public record MechanicJobStats(
    BigDecimal todayEarnings,
    BigDecimal yesterdayEarnings,
    BigDecimal totalEarnings,
    Long todayCompletedJobs,
    Long totalCompletedJobs) {}
