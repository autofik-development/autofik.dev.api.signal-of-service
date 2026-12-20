package com.autofik.sos.redis;

import com.autofik.sos.service.impl.RedisHealthGate;
import java.nio.charset.StandardCharsets;
import lombok.extern.slf4j.Slf4j;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.util.RawValue;

/**
 * Makes {@code convertAndSendToUser} reach the user's socket whichever pod holds it.
 *
 * <p>The simple STOMP broker is per pod: a push is delivered only to sockets on the pod that sent
 * it. With several replicas a REST call (create SOS, change status) lands on any pod, so its push
 * was lost unless that pod held the socket. This wraps the broker's template: a user push is
 * published once on a Redis channel, every pod receives it, and each delivers to the sockets it
 * has. The pod without that user's socket drops it.
 *
 * <p>{@link #sendToTopic} does the same for a {@code /topic} frame sent from code that runs on one
 * pod only, such as a Kafka listener in the shared consumer group: every pod delivers it to its own
 * subscribers.
 *
 * <p>Redis down falls back to a local send, which is the old single-pod behaviour. Frames go out in
 * the order Redis receives them (single dispatch thread, see {@code UserFrameRelayConfig}).
 */
@Component
@Slf4j
public class UserFrameRelay implements BeanPostProcessor, MessageListener {

  public static final String CHANNEL = "sos:user-frame";

  // user is null for a topic frame.
  private record Frame(String user, String destination, String json) {}

  // Providers, not beans: a BeanPostProcessor is created before the rest of the context, and must
  // not drag Redis or Jackson into that early phase.
  private final ObjectProvider<StringRedisTemplate> redis;
  private final ObjectProvider<ObjectMapper> mapper;
  private final ObjectProvider<RedisHealthGate> gate;

  // The real template, kept for delivery: the proxy handed to everyone else would publish again.
  private volatile SimpMessagingTemplate local;

  public UserFrameRelay(
      ObjectProvider<StringRedisTemplate> redis,
      ObjectProvider<ObjectMapper> mapper,
      ObjectProvider<RedisHealthGate> gate) {
    this.redis = redis;
    this.mapper = mapper;
    this.gate = gate;
  }

  @Override
  public Object postProcessAfterInitialization(Object bean, String beanName) {
    if (!(bean instanceof SimpMessagingTemplate template) || local != null) return bean;
    local = template;
    ProxyFactory proxy = new ProxyFactory(template);
    proxy.setProxyTargetClass(true);
    proxy.addAdvice(
        (MethodInterceptor)
            call -> {
              var m = call.getMethod();
              if (m.getName().equals("convertAndSendToUser")
                  && m.getParameterCount() == 3
                  && publish(
                      template,
                      (String) call.getArguments()[0],
                      (String) call.getArguments()[1],
                      call.getArguments()[2])) {
                return null;
              }
              return call.proceed();
            });
    return proxy.getProxy();
  }

  /** Sends a topic frame to its subscribers on every pod. */
  public void sendToTopic(String destination, Object payload) {
    if (!publish(local, null, destination, payload)) {
      local.convertAndSend(destination, payload);
    }
  }

  /** True when the frame is on Redis; false means the caller must send it locally. */
  private boolean publish(
      SimpMessagingTemplate template, String user, String destination, Object payload) {
    RedisHealthGate redisGate = gate.getObject();
    if (redisGate.isDown()) return false;
    try {
      // Converted here, with the template's own converter, so a relayed frame is byte-for-byte what
      // a local send would have produced.
      var converted = template.getMessageConverter().toMessage(payload, null);
      if (converted == null) return false;
      Object body = converted.getPayload();
      String json =
          body instanceof byte[] bytes
              ? new String(bytes, StandardCharsets.UTF_8)
              : body.toString();
      redis
          .getObject()
          .convertAndSend(
              CHANNEL, mapper.getObject().writeValueAsString(new Frame(user, destination, json)));
      return true;
    } catch (RuntimeException e) {
      redisGate.markDown();
      log.warn("User frame relay unavailable, sending locally: {}", e.toString());
      return false;
    }
  }

  @Override
  public void onMessage(Message message, byte[] pattern) {
    try {
      Frame frame = mapper.getObject().readValue(message.getBody(), Frame.class);
      // RawValue: the JSON is already built, so the converter must write it as is, not as a string.
      RawValue body = new RawValue(frame.json());
      if (frame.user() == null) {
        local.convertAndSend(frame.destination(), body);
      } else {
        local.convertAndSendToUser(frame.user(), frame.destination(), body);
      }
    } catch (Exception e) {
      log.error("Failed to deliver a relayed user frame: {}", e.toString());
    }
  }
}
