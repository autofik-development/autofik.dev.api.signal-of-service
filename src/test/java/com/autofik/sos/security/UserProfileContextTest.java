package com.autofik.sos.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.autofik.sos.domain.entity.User;
import com.autofik.sos.domain.entity.Vehicle;
import com.autofik.sos.domain.enums.FuelType;
import com.autofik.sos.repository.UserRepository;
import com.autofik.sos.repository.VehicleRepository;
import com.autofik.sos.service.impl.UserProfileSync;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** The driver profile the gateway puts in the user block, vehicles included. */
class UserProfileContextTest {

  private final ObjectMapper objectMapper = JsonMapper.builder().build();
  private static final UUID ID = UUID.randomUUID();

  private UserContext.User parse(String json) {
    return AppHeaderContext.from(
            name -> AppHeaderContext.USER_CONTEXT_HEADER.equals(name) ? json : null, objectMapper)
        .user();
  }

  @Test
  void theDriverProfileAndItsVehicles_areRead() {
    UserContext.User u =
        parse(
            "{\"user\":{\"uuid\":\""
                + ID
                + "\",\"role\":\"USER\",\"phoneNumber\":\"+855123456789\","
                + "\"profile\":{\"username\":\"bothtest15\",\"gender\":\"MALE\"},"
                + "\"vehicles\":[{\"id\":\"648123456789135\",\"carBrand\":\"Toyota\","
                + "\"carModel\":\"Camry\",\"carModelYear\":\"2022\",\"fuelType\":\"petrol\","
                + "\"licensePlate\":\"1A 2345\",\"image\":\"ignored\",\"isActive\":true}]}}");

    assertThat(u.uuid()).isEqualTo(ID.toString());
    assertThat(u.phoneNumber()).isEqualTo("+855123456789");
    assertThat(u.profile().username()).isEqualTo("bothtest15");
    assertThat(u.vehicles()).hasSize(1);
    assertThat(u.vehicles().get(0).id()).isEqualTo("648123456789135");
    assertThat(u.vehicles().get(0).fuelType()).isEqualTo("petrol");
    assertThat(u.vehicles().get(0).licensePlate()).isEqualTo("1A 2345");
  }

  @Test
  void aHeaderWithoutAProfile_stillParses() {
    UserContext.User u = parse("{\"user\":{\"uuid\":\"" + ID + "\",\"role\":\"USER\"}}");

    assertThat(u.uuid()).isEqualTo(ID.toString());
    assertThat(u.profile()).isNull();
    assertThat(u.vehicles()).isNull();
  }

  @Test
  void goldenUserContext_parsesResolvesIdentityAndSyncsProfile() throws IOException {
    String json = readGolden("/gateway/user-context.golden.json");
    UserContext.User u = parse(json);

    assertThat(u).isNotNull();
    assertThat(u.uuid()).isEqualTo("3f6c1a2e-8b4d-4c1e-9a7f-2d5e6b8c9a01");
    assertThat(u.role()).isEqualTo("USER");
    assertThat(u.deviceId()).isNull();
    assertThat(u.tokenStatus()).isEqualTo("success");
    assertThat(u.phoneNumber()).isEqualTo("+855123456789");
    assertThat(u.profile().username()).isEqualTo("jane_doe");
    assertThat(u.profile().profileImage()).isEqualTo("https://example.com/profile.jpg");
    assertThat(u.vehicles()).hasSize(1);
    UserContext.ContextVehicle vehicle = u.vehicles().get(0);
    assertThat(vehicle.id()).isEqualTo("vehicle-id");
    assertThat(vehicle.carBrand()).isEqualTo("Toyota");
    assertThat(vehicle.carModel()).isEqualTo("Camry");
    assertThat(vehicle.carModelYear()).isEqualTo("2022");
    assertThat(vehicle.fuelType()).isEqualTo("petrol");
    assertThat(vehicle.licensePlate()).isEqualTo("1A 2345");
    assertThat(vehicle.image()).isEqualTo("https://example.com/vehicle.jpg");

    CurrentUser caller =
        new MicroserviceTokenSdk(objectMapper)
            .resolveCurrentUser(
                name -> AppHeaderContext.USER_CONTEXT_HEADER.equals(name) ? json : null)
            .orElseThrow();
    assertThat(caller.id()).isEqualTo(UUID.fromString("3f6c1a2e-8b4d-4c1e-9a7f-2d5e6b8c9a01"));
    assertThat(caller.role()).isEqualTo(CallerRole.USER);
    assertThat(caller.deviceId()).isNull();

    UserRepository users = mock(UserRepository.class);
    VehicleRepository vehicles = mock(VehicleRepository.class);
    TransactionTemplate tx =
        new TransactionTemplate() {
          @Override
          public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(new SimpleTransactionStatus());
          }
        };
    when(users.findById(caller.id())).thenReturn(Optional.empty());
    when(users.findByPhone("+855123456789")).thenReturn(Optional.empty());
    when(users.save(any(User.class))).thenAnswer(i -> i.getArgument(0));
    when(vehicles.findById("vehicle-id")).thenReturn(Optional.empty());

    new UserProfileSync(users, vehicles, tx).sync(caller.id(), u);

    ArgumentCaptor<User> savedUser = ArgumentCaptor.forClass(User.class);
    verify(users).save(savedUser.capture());
    assertThat(savedUser.getValue().getUserId()).isEqualTo(caller.id());
    assertThat(savedUser.getValue().getName()).isEqualTo("jane_doe");
    assertThat(savedUser.getValue().getPhone()).isEqualTo("+855123456789");
    assertThat(savedUser.getValue().getProfileImage()).isEqualTo("https://example.com/profile.jpg");
    assertThat(savedUser.getValue().getRole()).isEqualTo("USER");

    ArgumentCaptor<Vehicle> savedVehicle = ArgumentCaptor.forClass(Vehicle.class);
    verify(vehicles).save(savedVehicle.capture());
    assertThat(savedVehicle.getValue().getId()).isEqualTo("vehicle-id");
    assertThat(savedVehicle.getValue().getCarBrand()).isEqualTo("Toyota");
    assertThat(savedVehicle.getValue().getCarModel()).isEqualTo("Camry");
    assertThat(savedVehicle.getValue().getCarModelYear()).isEqualTo("2022");
    assertThat(savedVehicle.getValue().getFuelType()).isEqualTo(FuelType.PETROL);
    assertThat(savedVehicle.getValue().getLicensePlate()).isEqualTo("1A 2345");
    assertThat(savedVehicle.getValue().getImage()).isEqualTo("https://example.com/vehicle.jpg");
  }

  private static String readGolden(String resourcePath) throws IOException {
    try (InputStream in = UserProfileContextTest.class.getResourceAsStream(resourcePath)) {
      if (in == null) {
        throw new IllegalStateException("Missing test resource: " + resourcePath);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
