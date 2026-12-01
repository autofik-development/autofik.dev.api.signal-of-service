package com.autofik.sos.controller;

import com.autofik.sos.dto.response.CustomerDashboardResponse;
import com.autofik.sos.dto.response.MechanicDashboardResponse;
import com.autofik.sos.security.AuthMechanic;
import com.autofik.sos.security.AuthUser;
import com.autofik.sos.security.CurrentUser;
import com.autofik.sos.service.DashboardService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST Controller for aggregated mechanic and customer home dashboard data.
 *
 * <p>Routes sit under {@code /api/v1/mechanics/dashboard} and {@code /api/v1/sos/dashboard};
 * literal segments take precedence over {@code /{mechanicId}} and {@code /{sosId}} in Spring MVC.
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@Validated
public class DashboardController {

  private final DashboardService dashboardService;

  // GET /api/v1/mechanics/dashboard?recentLimit=5 — Aggregated mechanic home dashboard
  @GetMapping("/mechanics/dashboard")
  public MechanicDashboardResponse getMechanicDashboard(
      @RequestParam(defaultValue = "5") @Min(1) @Max(20) int recentLimit,
      @AuthMechanic CurrentUser mechanic) {
    return dashboardService.getMechanicDashboard(mechanic.id(), recentLimit);
  }

  // GET /api/v1/sos/dashboard?recentLimit=5 — Aggregated customer dashboard summary
  @GetMapping("/sos/dashboard")
  @PreAuthorize("hasRole('USER')")
  public CustomerDashboardResponse getCustomerDashboard(
      @RequestParam(defaultValue = "5") @Min(1) @Max(20) int recentLimit,
      @AuthUser CurrentUser caller) {
    return dashboardService.getCustomerDashboard(caller.id(), recentLimit);
  }
}
