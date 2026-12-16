package com.autofik.sos.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.autofik.sos.SosApplication;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.user.SimpUserRegistry;

/**
 * Two app instances on the same Postgres and Redis, like two replicas behind a load balancer. This
 * class's own context is pod A; pod B is a second instance started here. A client holds its socket
 * on pod B, and pod A sends the push, which is what a REST call that lands on another pod does.
 */
class UserFrameRelayTwoPodIntegrationTest extends FlowTestSupport {

  private static final Duration WAIT = Duration.ofSeconds(10);
  private static final String QUEUE = "/user/queue/sos-updates";

  private static ConfigurableApplicationContext podB;
  private static int podBPort;

  @Autowired private SimpMessagingTemplate podA;

  // Not @BeforeAll: that runs before Spring builds pod A, and pod A is what creates the schema.
  @BeforeEach
  void startPodB() {
    if (podB != null) return;
    Map<String, Supplier<Object>> collected = new LinkedHashMap<>();
    IntegrationTestBase.infrastructure(collected::put);
    List<String> args = new ArrayList<>();
    collected.forEach((name, value) -> args.add("--" + name + "=" + value.get()));
    // Pod A already created the schema; create-drop here would drop it under pod A.
    args.add("--spring.jpa.hibernate.ddl-auto=none");
    podB = new SpringApplication(SosApplication.class).run(args.toArray(String[]::new));
    podBPort = podB.getEnvironment().getProperty("local.server.port", Integer.class);
  }

  @AfterAll
  static void stopPodB() {
    if (podB != null) podB.close();
  }

  private void awaitSubscribed(SimpUserRegistry registry, UUID user) throws InterruptedException {
    long deadline = System.currentTimeMillis() + WAIT.toMillis();
    while (System.currentTimeMillis() < deadline) {
      var found = registry.getUser(user.toString());
      if (found != null
          && found.getSessions().stream()
              .flatMap(s -> s.getSubscriptions().stream())
              .anyMatch(sub -> QUEUE.equals(sub.getDestination()))) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("no subscription to " + QUEUE + " for " + user);
  }

  /** What every replica did before the relay: the template without it. */
  private SimpMessagingTemplate withoutRelay() throws Exception {
    return (SimpMessagingTemplate) ((Advised) podA).getTargetSource().getTarget();
  }

  private static Map<String, Object> frame(String type) {
    return Map.of("type", type);
  }

  @Test
  void podsAreSeparate_theSocketOnPodBIsNotKnownToPodA() throws Exception {
    UUID user = UUID.randomUUID();
    StompSession socket = stomp.connect(podBPort, "user-context", userContext(user));
    subscribe(socket, QUEUE);
    awaitSubscribed(podB.getBean(SimpUserRegistry.class), user);

    assertThat(simpUsers.getUser(user.toString())).as("pod A has no such user").isNull();
    socket.disconnect();
  }

  @Test
  void withoutTheRelay_aPushFromPodA_neverReachesTheSocketOnPodB() throws Exception {
    UUID user = UUID.randomUUID();
    StompSession socket = stomp.connect(podBPort, "user-context", userContext(user));
    Tap tap = subscribe(socket, QUEUE);
    awaitSubscribed(podB.getBean(SimpUserRegistry.class), user);

    withoutRelay().convertAndSendToUser(user.toString(), "/queue/sos-updates", frame("LOST"));

    assertThat(tap.next(Duration.ofSeconds(4))).as("the bug: dropped on the way").isNull();
    socket.disconnect();
  }

  @Test
  void withTheRelay_aPushFromPodA_reachesTheSocketOnPodB_once() throws Exception {
    UUID user = UUID.randomUUID();
    StompSession socket = stomp.connect(podBPort, "user-context", userContext(user));
    Tap tap = subscribe(socket, QUEUE);
    awaitSubscribed(podB.getBean(SimpUserRegistry.class), user);

    podA.convertAndSendToUser(user.toString(), "/queue/sos-updates", frame("TWO_POD_PROOF"));

    assertThat(tap.next(WAIT)).isEqualTo("{\"type\":\"TWO_POD_PROOF\"}");
    assertThat(tap.next(Duration.ofSeconds(2))).as("delivered once, not twice").isNull();
    socket.disconnect();
  }

  @Test
  void withTheRelay_aPushStillReachesASocketOnTheSamePod_once() throws Exception {
    UUID user = UUID.randomUUID();
    StompSession socket = stomp.connect(port, "user-context", userContext(user));
    Tap tap = subscribe(socket, QUEUE);
    awaitSubscribed(simpUsers, user);

    podA.convertAndSendToUser(user.toString(), "/queue/sos-updates", frame("SAME_POD"));

    assertThat(tap.next(WAIT)).isEqualTo("{\"type\":\"SAME_POD\"}");
    assertThat(tap.next(Duration.ofSeconds(2))).as("delivered once, not twice").isNull();
    socket.disconnect();
  }
}
