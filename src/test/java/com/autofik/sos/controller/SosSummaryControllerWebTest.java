package com.autofik.sos.controller;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.autofik.sos.config.SecurityConfig;
import com.autofik.sos.config.WebConfig;
import com.autofik.sos.domain.enums.SosStatus;
import com.autofik.sos.dto.response.CustomerSosSummaryResponse;
import com.autofik.sos.dto.response.MechanicSosSummaryResponse;
import com.autofik.sos.exception.GlobalExceptionHandler;
import com.autofik.sos.middleware.AuthMiddleware;
import com.autofik.sos.security.AuthErrorResponder;
import com.autofik.sos.security.AuthMechanicArgumentResolver;
import com.autofik.sos.security.AuthUserArgumentResolver;
import com.autofik.sos.security.GatewayIdentityFilter;
import com.autofik.sos.security.MicroserviceTokenSdk;
import com.autofik.sos.service.MechanicService;
import com.autofik.sos.service.SosService;
import com.autofik.sos.service.SosSummaryService;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(
    controllers = {SosSummaryController.class, MechanicController.class, SosController.class})
@Import({
  WebConfig.class,
  SecurityConfig.class,
  GlobalExceptionHandler.class,
  AuthMiddleware.class,
  AuthUserArgumentResolver.class,
  AuthMechanicArgumentResolver.class,
  AuthErrorResponder.class,
  MicroserviceTokenSdk.class,
  GatewayIdentityFilter.class
})
class SosSummaryControllerWebTest {

  @Autowired private MockMvc mockMvc;

  @MockitoBean private SosSummaryService sosSummaryService;
  @MockitoBean private MechanicService mechanicService;
  @MockitoBean private SosService sosService;

  @Test
  void mechanicSummary_allowsMechanicAndExcludesOtherServiceFields() throws Exception {
    UUID mechanicId = UUID.randomUUID();
    MechanicSosSummaryResponse body =
        new MechanicSosSummaryResponse(
            mechanicId,
            true,
            new BigDecimal("48.50"),
            new BigDecimal("43.30"),
            new BigDecimal("12.0"),
            new BigDecimal("100.00"),
            5L,
            10L,
            new BigDecimal("95.0"),
            20L,
            19L,
            null,
            null,
            List.of(),
            0L);
    when(sosSummaryService.getMechanicSummary(mechanicId, null, 0, 5)).thenReturn(body);

    String mechHeader = "{\"mechanic\":{\"uuid\":\"" + mechanicId + "\",\"role\":\"MECHANIC\"}}";

    mockMvc
        .perform(get("/api/v1/sos/summary/mechanic").header("mechanic-context", mechHeader))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.mechanicId").value(mechanicId.toString()))
        .andExpect(jsonPath("$.todayEarnings").value(48.50))
        .andExpect(jsonPath("$.acceptanceRate").value(95.0))
        .andExpect(jsonPath("$.tokenBalance").doesNotExist())
        .andExpect(jsonPath("$.ratingAvg").doesNotExist())
        .andExpect(jsonPath("$.ratingCount").doesNotExist())
        .andExpect(jsonPath("$.fullName").doesNotExist())
        .andExpect(jsonPath("$.profileImage").doesNotExist());

    verify(sosSummaryService).getMechanicSummary(mechanicId, null, 0, 5);
  }

  @Test
  void mechanicSummary_passesStatusAndPagingToService() throws Exception {
    UUID mechanicId = UUID.randomUUID();
    MechanicSosSummaryResponse body =
        new MechanicSosSummaryResponse(
            mechanicId,
            true,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            BigDecimal.ZERO,
            0L,
            0L,
            null,
            0L,
            0L,
            null,
            null,
            List.of(),
            42L);
    when(sosSummaryService.getMechanicSummary(mechanicId, SosStatus.IN_PROGRESS, 2, 10))
        .thenReturn(body);

    String mechHeader = "{\"mechanic\":{\"uuid\":\"" + mechanicId + "\",\"role\":\"MECHANIC\"}}";

    mockMvc
        .perform(
            get("/api/v1/sos/summary/mechanic")
                .param("status", "IN_PROGRESS")
                .param("page", "2")
                .param("recentLimit", "10")
                .header("mechanic-context", mechHeader))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalJobs").value(42));

    verify(sosSummaryService).getMechanicSummary(mechanicId, SosStatus.IN_PROGRESS, 2, 10);
  }

  @Test
  void customerSummary_allowsUserAndExcludesOtherServiceFields() throws Exception {
    UUID userId = UUID.randomUUID();
    CustomerSosSummaryResponse body =
        new CustomerSosSummaryResponse(
            userId,
            3L,
            2L,
            1L,
            0L,
            new BigDecimal("25.00"),
            new BigDecimal("10.00"),
            null,
            null,
            List.of());
    when(sosSummaryService.getCustomerSummary(userId, 10)).thenReturn(body);

    String userHeader = "{\"user\":{\"uuid\":\"" + userId + "\",\"role\":\"USER\"}}";

    mockMvc
        .perform(
            get("/api/v1/sos/summary/customer")
                .param("recentLimit", "10")
                .header("user-context", userHeader))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.userId").value(userId.toString()))
        .andExpect(jsonPath("$.totalRequests").value(3))
        .andExpect(jsonPath("$.tokenBalance").doesNotExist())
        .andExpect(jsonPath("$.name").doesNotExist())
        .andExpect(jsonPath("$.profileImage").doesNotExist());

    verify(sosSummaryService).getCustomerSummary(userId, 10);
  }

  @Test
  void roleGuardsAndAnonymousRequests_returnExpectedAuthStatuses() throws Exception {
    String userHeader = "{\"user\":{\"uuid\":\"" + UUID.randomUUID() + "\",\"role\":\"USER\"}}";
    String mechHeader =
        "{\"mechanic\":{\"uuid\":\"" + UUID.randomUUID() + "\",\"role\":\"MECHANIC\"}}";

    mockMvc.perform(get("/api/v1/sos/summary/mechanic")).andExpect(status().isUnauthorized());
    mockMvc.perform(get("/api/v1/sos/summary/customer")).andExpect(status().isUnauthorized());

    mockMvc
        .perform(get("/api/v1/sos/summary/mechanic").header("user-context", userHeader))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(get("/api/v1/sos/summary/customer").header("mechanic-context", mechHeader))
        .andExpect(status().isForbidden());
  }

  @Test
  void recentLimitOutOfRange_returns400() throws Exception {
    String userHeader = "{\"user\":{\"uuid\":\"" + UUID.randomUUID() + "\",\"role\":\"USER\"}}";
    String mechHeader =
        "{\"mechanic\":{\"uuid\":\"" + UUID.randomUUID() + "\",\"role\":\"MECHANIC\"}}";

    mockMvc
        .perform(
            get("/api/v1/sos/summary/mechanic")
                .param("recentLimit", "0")
                .header("mechanic-context", mechHeader))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.details.recentLimit").exists());

    mockMvc
        .perform(
            get("/api/v1/sos/summary/customer")
                .param("recentLimit", "21")
                .header("user-context", userHeader))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.details.recentLimit").exists());
  }
}
