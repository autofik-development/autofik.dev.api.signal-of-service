package com.autofik.sos.repository.projection;

import com.autofik.sos.domain.enums.SosStatus;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

public record CustomerRecentSosRow(
    UUID sosId,
    String problemType,
    String locationAddress,
    SosStatus status,
    BigDecimal price,
    UUID mechanicId,
    LocalDateTime createdAt,
    LocalDateTime jobCompletedAt,
    LocalDateTime updatedAt) {}
