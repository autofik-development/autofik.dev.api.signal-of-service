package com.autofik.sos.controller;

import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.dto.response.CustomerSosSummaryResponse;
import com.autofik.sos.dto.response.MechanicSosSummaryResponse;
import com.autofik.sos.security.AuthMechanic;
import com.autofik.sos.security.AuthUser;
import com.autofik.sos.security.CurrentUser;
import com.autofik.sos.service.SosSummaryService;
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
 * REST Controller for aggregated customer and mechanic SOS summary data.
 *
 * <p>Routes sit under {@code /api/v1/sos/summary/customer} and {@code
 * /api/v1/sos/summary/mechanic}.
 */
@RestController
@RequestMapping("/api/v1/sos/summary")
@RequiredArgsConstructor
@Validated
public class SosSummaryController {

  private final SosSummaryService sosSummaryService;

  // GET /api/v1/sos/summary/mechanic?status=&page=0&recentLimit=5 — Mechanic summary + job list
  // recentJobs lists the mechanic's jobs of every status, newest first, one page at a time
  // (page size = recentLimit); status narrows it, totalJobs counts all matches for paging.
  @GetMapping("/mechanic")
  public MechanicSosSummaryResponse getMechanicSummary(
      @RequestParam(required = false) SosStatus status,
      @RequestParam(defaultValue = "0") @Min(0) int page,
      @RequestParam(defaultValue = "5") @Min(1) @Max(20) int recentLimit,
      @AuthMechanic CurrentUser mechanic) {
    return sosSummaryService.getMechanicSummary(mechanic.id(), status, page, recentLimit);
  }

  // GET /api/v1/sos/summary/customer?recentLimit=5 — Aggregated customer SOS summary
  @GetMapping("/customer")
  @PreAuthorize("hasRole('USER')")
  public CustomerSosSummaryResponse getCustomerSummary(
      @RequestParam(defaultValue = "5") @Min(1) @Max(20) int recentLimit,
      @AuthUser CurrentUser caller) {
    return sosSummaryService.getCustomerSummary(caller.id(), recentLimit);
  }
}
