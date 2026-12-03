package com.autofik.sos.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.autofik.sos.domain.entity.Mechanic;
import com.autofik.sos.domain.entity.MechanicRate;
import com.autofik.sos.domain.entity.MechanicSkill;
import com.autofik.sos.domain.enums.MechanicRole;
import com.autofik.sos.repository.MechanicRateRepository;
import com.autofik.sos.repository.MechanicRepository;
import com.autofik.sos.repository.MechanicSkillRepository;
import com.autofik.sos.service.impl.MechanicProfileSync;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** The profile SSO puts in the mechanic block, in both shapes it can arrive in. */
class MechanicProfileContextTest {

  private final ObjectMapper objectMapper = JsonMapper.builder().build();
  private static final UUID ID = UUID.randomUUID();

  // Trimmed from SSO's "GET mechanic profile" response. mechanicId is a display number, not a uuid.
  private static final String MECHANIC =
      """
      {"uuid":"%s","mechanicId":"87654321","phoneNumber":"+855123456789","role":"MECHANIC",
       "mechanicType":"freelance","status":"offline","referralCode":"USC-123-4567",
       "profile":{"fullName":"John Doe","email":"john.doe@example.com","dob":"2004-06-15"},
       "skillService":{"skillTag":["engine_repair","brake_service","oil_change"],"serviceRadiusKm":50},
       "avgRate":"4.80","otpVerify":true,"profileVerify":true}
      """
          .formatted(ID);

  private MechanicContext.Mechanic parse(String json) {
    return AppHeaderContext.from(
            name -> AppHeaderContext.MECHANIC_CONTEXT_HEADER.equals(name) ? json : null,
            objectMapper)
        .mechanic();
  }

  private void assertFullProfile(MechanicContext.Mechanic m) {
    assertThat(m).isNotNull();
    assertThat(m.uuid()).isEqualTo(ID.toString());
    assertThat(m.phoneNumber()).isEqualTo("+855123456789");
    assertThat(m.mechanicType()).isEqualTo("freelance");
    assertThat(m.profile().fullName()).isEqualTo("John Doe");
    assertThat(m.profile().email()).isEqualTo("john.doe@example.com");
    assertThat(m.skillService().skillTag())
        .containsExactly("engine_repair", "brake_service", "oil_change");
    assertThat(m.skillService().serviceRadiusKm()).isEqualTo(50);
    assertThat(m.avgRate()).isEqualTo("4.80");
  }

  @Test
  void theMechanicBlockAtTheTopLevel_isRead() {
    assertFullProfile(parse("{\"mechanic\":" + MECHANIC + "}"));
  }

  @Test
  void ssosEnvelope_isRead() {
    assertFullProfile(
        parse(
            "{\"status\":\"success\",\"code\":\"PROFILE_GET_SUCCESS\",\"data\":{\"mechanic\":"
                + MECHANIC
                + "}}"));
  }

  // The gateway now sends avgRate as a JSON number; the whole header must still parse.
  @Test
  void numericAvgRate_isRead() {
    MechanicContext.Mechanic m =
        parse("{\"mechanic\":" + MECHANIC.replace("\"avgRate\":\"4.80\"", "\"avgRate\":4.8") + "}");

    assertThat(m).isNotNull();
    assertThat(m.uuid()).isEqualTo(ID.toString());
    assertThat(m.profile().fullName()).isEqualTo("John Doe");
    assertThat(new java.math.BigDecimal(m.avgRate())).isEqualByComparingTo("4.8");
  }

  @Test
  void aHeaderFromBeforeTheProfileExisted_stillParses_withNoProfile() {
    MechanicContext.Mechanic m =
        parse(
            "{\"mechanic\":{\"uuid\":\""
                + ID
                + "\",\"otpVerify\":true,\"profileVerify\":true,\"tokenStatus\":\"active\","
                + "\"isLogout\":false}}");

    assertThat(m.uuid()).isEqualTo(ID.toString());
    assertThat(m.profile()).isNull();
    assertThat(m.skillService()).isNull();
    assertThat(m.avgRate()).isNull();
  }

  @Test
  void goldenMechanicContext_parsesResolvesIdentityAndSyncsProfile() throws IOException {
    String json = readGolden("/gateway/mechanic-context.golden.json");
    MechanicContext.Mechanic m = parse(json);

    assertThat(m).isNotNull();
    assertThat(m.uuid()).isEqualTo("7b2e9d40-1c3a-4f5e-8d6b-0a9c8e7f6d52");
    assertThat(m.role()).isEqualTo("MECHANIC");
    assertThat(m.deviceId()).isNull();
    assertThat(m.tokenStatus()).isEqualTo("success");
    assertThat(m.phoneNumber()).isEqualTo("+855123456789");
    assertThat(m.mechanicType()).isEqualTo("freelance");
    assertThat(m.profile().fullName()).isEqualTo("Jane Doe");
    assertThat(m.profile().email()).isEqualTo("jane@example.com");
    assertThat(m.profile().profileImage()).isEqualTo("https://example.com/profile.jpg");
    assertThat(m.skillService().skillTag()).containsExactly("engine-repair");
    assertThat(m.skillService().serviceRadiusKm()).isEqualTo(20);
    assertThat(m.avgRate()).isEqualTo("4.8");

    CurrentUser caller =
        new MicroserviceTokenSdk(objectMapper)
            .resolveCurrentUser(
                name -> AppHeaderContext.MECHANIC_CONTEXT_HEADER.equals(name) ? json : null)
            .orElseThrow();
    assertThat(caller.id()).isEqualTo(UUID.fromString("7b2e9d40-1c3a-4f5e-8d6b-0a9c8e7f6d52"));
    assertThat(caller.role()).isEqualTo(CallerRole.MECHANIC);
    assertThat(caller.deviceId()).isNull();

    MechanicRepository mechanics = mock(MechanicRepository.class);
    MechanicSkillRepository skills = mock(MechanicSkillRepository.class);
    MechanicRateRepository rates = mock(MechanicRateRepository.class);
    TransactionTemplate tx =
        new TransactionTemplate() {
          @Override
          public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(new SimpleTransactionStatus());
          }
        };
    when(mechanics.findById(caller.id())).thenReturn(Optional.empty());
    when(mechanics.save(any(Mechanic.class))).thenAnswer(i -> i.getArgument(0));
    when(skills.findByMechanicMechanicId(caller.id())).thenReturn(List.of());
    when(rates.findByMechanic(any())).thenReturn(Optional.empty());

    new MechanicProfileSync(mechanics, skills, rates, tx).sync(caller.id(), m);

    ArgumentCaptor<Mechanic> savedMechanic = ArgumentCaptor.forClass(Mechanic.class);
    verify(mechanics).save(savedMechanic.capture());
    assertThat(savedMechanic.getValue().getMechanicId()).isEqualTo(caller.id());
    assertThat(savedMechanic.getValue().getFullName()).isEqualTo("Jane Doe");
    assertThat(savedMechanic.getValue().getPhoneNumber()).isEqualTo("+855123456789");
    assertThat(savedMechanic.getValue().getEmail()).isEqualTo("jane@example.com");
    assertThat(savedMechanic.getValue().getProfileImage())
        .isEqualTo("https://example.com/profile.jpg");
    assertThat(savedMechanic.getValue().getMechanicRole()).isEqualTo(MechanicRole.FREELANCE);
    assertThat(savedMechanic.getValue().getRole()).isEqualTo("MECHANIC");
    assertThat(savedMechanic.getValue().getServiceRadiusKm()).isEqualTo(20);

    ArgumentCaptor<MechanicSkill> savedSkill = ArgumentCaptor.forClass(MechanicSkill.class);
    verify(skills).save(savedSkill.capture());
    assertThat(savedSkill.getValue().getSkillTags()).containsExactly("ENGINE-REPAIR");

    ArgumentCaptor<MechanicRate> savedRate = ArgumentCaptor.forClass(MechanicRate.class);
    verify(rates).save(savedRate.capture());
    assertThat(savedRate.getValue().getRatingAvg()).isEqualByComparingTo("4.80");
  }

  private static String readGolden(String resourcePath) throws IOException {
    try (InputStream in = MechanicProfileContextTest.class.getResourceAsStream(resourcePath)) {
      if (in == null) {
        throw new IllegalStateException("Missing test resource: " + resourcePath);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
