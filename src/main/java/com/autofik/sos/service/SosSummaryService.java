package com.autofik.sos.service;

import com.autofik.sos.dto.response.CustomerSosSummaryResponse;
import com.autofik.sos.dto.response.MechanicSosSummaryResponse;
import java.util.UUID;

public interface SosSummaryService {
  MechanicSosSummaryResponse getMechanicSummary(UUID mechanicId, int recentLimit);

  CustomerSosSummaryResponse getCustomerSummary(UUID userId, int recentLimit);
}
