package com.autofik.sos.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.autofik.sos.config.SecurityConfig;
import com.autofik.sos.config.WebConfig;
import com.autofik.sos.controller.SosController;
import com.autofik.sos.dto.request.CreateSosRequest;
import com.autofik.sos.middleware.AuthMiddleware;
import com.autofik.sos.security.AuthErrorResponder;
import com.autofik.sos.security.AuthMechanicArgumentResolver;
import com.autofik.sos.security.AuthUserArgumentResolver;
import com.autofik.sos.security.GatewayIdentityFilter;
import com.autofik.sos.security.MicroserviceTokenSdk;
import com.autofik.sos.service.SosService;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** The validation log line, through the real {@code POST /api/v1/sos} and its advice chain. */
@WebMvcTest(controllers = SosController.class)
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
class ValidationInputLogWebTest {

  private static final UUID DRIVER = UUID.randomUUID();
  private static final String USER_HEADER =
      "{\"user\":{\"uuid\":\"" + DRIVER + "\",\"role\":\"USER\"}}";

  @Autowired private MockMvc mockMvc;

  @MockitoBean private SosService sosService;

  @Test
  void snakeCaseBody_is400_andTheLogNamesWhatWasSentAndWhatWasNot() throws Exception {
    List<String> warnings =
        captureWarnings(
            () ->
                mockMvc
                    .perform(
                        post("/api/v1/sos")
                            .header("user-context", USER_HEADER)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(
                                "{\"user_id\":\""
                                    + DRIVER
                                    + "\",\"service_group_id\":\"g\",\"vehicle_id\":\"v\","
                                    + "\"latitude\":11.5564,\"longitude\":104.9282}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.details.userId").value("must not be null")));

    assertThat(warnings).hasSize(1);
    assertThat(warnings.get(0))
        .startsWith("Validation failed on POST /api/v1/sos: CreateSosRequest")
        .contains(" sent=[user_id, service_group_id, vehicle_id, latitude, longitude]")
        .contains(" ignored=[user_id, service_group_id, vehicle_id]")
        .contains(" notSent=[userId, serviceGroupId, description, vehicleId, broadcastRadiusKm]")
        .doesNotContain(DRIVER.toString())
        .doesNotContain("11.5564");
  }

  /** The advice reads the body itself: a valid body must still reach the service intact. */
  @Test
  void validBody_stillParsesAndReachesTheService() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/sos")
                .header("user-context", USER_HEADER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"userId\":\""
                        + DRIVER
                        + "\",\"serviceGroupId\":\"g\",\"vehicleId\":\"v\","
                        + "\"latitude\":11.5564,\"longitude\":104.9282}"))
        .andExpect(status().isCreated());

    ArgumentCaptor<CreateSosRequest> sent = ArgumentCaptor.forClass(CreateSosRequest.class);
    verify(sosService).create(sent.capture());
    assertThat(sent.getValue())
        .isEqualTo(new CreateSosRequest(DRIVER, "g", null, 11.5564, 104.9282, "v", null));
  }

  private interface Action {
    void run() throws Exception;
  }

  private static List<String> captureWarnings(Action action) throws Exception {
    List<String> messages = new CopyOnWriteArrayList<>();
    AbstractAppender appender =
        new AbstractAppender("capture", null, null, true, Property.EMPTY_ARRAY) {
          @Override
          public void append(LogEvent event) {
            if (event.getLevel() == Level.WARN) {
              messages.add(event.getMessage().getFormattedMessage());
            }
          }
        };
    appender.start();
    Logger logger = (Logger) LogManager.getLogger(GlobalExceptionHandler.class);
    Level previous = logger.getLevel();
    logger.setLevel(Level.WARN);
    logger.addAppender(appender);
    try {
      action.run();
    } finally {
      logger.removeAppender(appender);
      logger.setLevel(previous);
    }
    return messages;
  }
}
