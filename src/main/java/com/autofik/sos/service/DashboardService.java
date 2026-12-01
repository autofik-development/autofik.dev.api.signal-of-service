package com.autofik.sos.service;

import com.autofik.sos.dto.response.CustomerDashboardResponse;
import com.autofik.sos.dto.response.MechanicDashboardResponse;
import java.util.UUID;

public interface DashboardService {
  MechanicDashboardResponse getMechanicDashboard(UUID mechanicId, int recentLimit);

  CustomerDashboardResponse getCustomerDashboard(UUID userId, int recentLimit);
}
