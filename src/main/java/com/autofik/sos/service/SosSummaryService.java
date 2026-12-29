package com.autofik.sos.service;

import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.dto.response.CustomerSosSummaryResponse;
import com.autofik.sos.dto.response.MechanicSosSummaryResponse;
import java.util.UUID;

public interface SosSummaryService {
  /** {@code status} null lists jobs of every status; {@code page}/{@code size} page the list. */
  MechanicSosSummaryResponse getMechanicSummary(
      UUID mechanicId, SosStatus status, int page, int size);

  CustomerSosSummaryResponse getCustomerSummary(UUID userId, int recentLimit);
}
