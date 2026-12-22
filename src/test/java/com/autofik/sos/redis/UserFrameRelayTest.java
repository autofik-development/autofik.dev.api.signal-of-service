package com.autofik.sos.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.autofik.sos.service.impl.RedisHealthGate;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.messaging.converter.MessageConverter;
import org.springframework.messaging.converter.SimpleMessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import tools.jackson.databind.json.JsonMapper;

class UserFrameRelayTest {

  private final JsonMapper mapper = JsonMapper.builder().build();
  private StringRedisTemplate redis;
  private RedisHealthGate gate;
  private MessageChannel channel;
  private SimpMessagingTemplate proxied;
  private UserFrameRelay relay;

  @SuppressWarnings("unchecked")
  private static <T> ObjectProvider<T> provider(T value) {
    ObjectProvider<T> p = mock(ObjectProvider.class);
    when(p.getObject()).thenReturn(value);
    return p;
  }

  @BeforeEach
  void setUp() {
    redis = mock(StringRedisTemplate.class);
    gate = new RedisHealthGate();
    channel = mock(MessageChannel.class);
    when(channel.send(any(), anyLong())).thenReturn(true);
    when(channel.send(any())).thenReturn(true);
    SimpMessagingTemplate real = new SimpMessagingTemplate(channel);
    real.setMessageConverter(new JacksonJsonMessageConverter());
    relay = new UserFrameRelay(provider(redis), provider(mapper), provider(gate));
    proxied = (SimpMessagingTemplate) relay.postProcessAfterInitialization(real, "t");
  }

  @Test
  void userPush_goesToRedisOnce_andIsNotSentLocally() {
    proxied.convertAndSendToUser("u1", "/queue/sos-updates", Map.of("type", "X"));

    ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
    verify(redis).convertAndSend(eq(UserFrameRelay.CHANNEL), body.capture());
    assertThat(body.getValue()).contains("u1", "/queue/sos-updates", "type");
    verify(channel, never()).send(any(), anyLong());
    verify(channel, never()).send(any());
  }

  @Test
  void redisDown_sendsLocally() {
    gate.markDown();

    proxied.convertAndSendToUser("u1", "/queue/sos-updates", Map.of("type", "X"));

    verify(redis, never()).convertAndSend(any(String.class), any(String.class));
    verify(channel).send(any());
  }

  @Test
  void redisThrows_sendsLocally_andMarksRedisDown() {
    when(redis.convertAndSend(any(String.class), any(String.class)))
        .thenThrow(new IllegalStateException("redis down"));

    proxied.convertAndSendToUser("u1", "/queue/sos-updates", Map.of("type", "X"));

    verify(channel).send(any());
    assertThat(gate.isDown()).isTrue();
  }

  private SimpMessagingTemplate proxiedWith(MessageConverter converter) {
    SimpMessagingTemplate real = new SimpMessagingTemplate(channel);
    real.setMessageConverter(converter);
    UserFrameRelay other = new UserFrameRelay(provider(redis), provider(mapper), provider(gate));
    return (SimpMessagingTemplate) other.postProcessAfterInitialization(real, "t2");
  }

  @Test
  void nonByteArrayBody_isRelayedAsItsString() {
    proxiedWith(new SimpleMessageConverter())
        .convertAndSendToUser("u1", "/queue/sos-updates", "plain text");

    ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
    verify(redis).convertAndSend(eq(UserFrameRelay.CHANNEL), body.capture());
    assertThat(body.getValue()).contains("u1", "plain text");
  }

  @Test
  void converterThatCannotConvert_isLeftToTheLocalSend_andNothingGoesToRedis() {
    SimpMessagingTemplate template = proxiedWith(mock(MessageConverter.class));

    assertThatThrownBy(
            () -> template.convertAndSendToUser("u1", "/queue/sos-updates", Map.of("type", "X")))
        .isInstanceOf(MessageConversionException.class);
    verify(redis, never()).convertAndSend(any(String.class), any(String.class));
  }

  @Test
  void otherSends_arePassedThrough() {
    proxied.convertAndSend("/topic/sos/1/location", (Object) Map.of("a", 1));

    verify(redis, never()).convertAndSend(any(String.class), any(String.class));
    verify(channel).send(any());
  }

  @Test
  void topicFrame_goesToRedisOnce_andEveryPodDeliversItToItsSubscribers() {
    relay.sendToTopic("/topic/sos/1/media", Map.of("type", "X"));

    ArgumentCaptor<String> published = ArgumentCaptor.forClass(String.class);
    verify(redis).convertAndSend(eq(UserFrameRelay.CHANNEL), published.capture());
    verify(channel, never()).send(any());

    relay.onMessage(
        new DefaultMessage(
            UserFrameRelay.CHANNEL.getBytes(StandardCharsets.UTF_8),
            published.getValue().getBytes(StandardCharsets.UTF_8)),
        null);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Message<?>> sent = ArgumentCaptor.forClass(Message.class);
    verify(channel).send(sent.capture());
    assertThat(sent.getValue().getHeaders().get("simpDestination")).isEqualTo("/topic/sos/1/media");
    Object payload = sent.getValue().getPayload();
    String json =
        payload instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : payload.toString();
    assertThat(json).isEqualTo("{\"type\":\"X\"}");
  }

  @Test
  void topicFrame_redisDown_sendsLocally() {
    gate.markDown();

    relay.sendToTopic("/topic/sos/1/media", Map.of("type", "X"));

    verify(redis, never()).convertAndSend(any(String.class), any(String.class));
    verify(channel).send(any());
  }

  @Test
  void relayedFrame_isDeliveredToTheLocalUser_asTheSameJson() {
    proxied.convertAndSendToUser("u1", "/queue/sos-updates", Map.of("type", "X"));
    ArgumentCaptor<String> published = ArgumentCaptor.forClass(String.class);
    verify(redis).convertAndSend(eq(UserFrameRelay.CHANNEL), published.capture());

    relay.onMessage(
        new DefaultMessage(
            UserFrameRelay.CHANNEL.getBytes(StandardCharsets.UTF_8),
            published.getValue().getBytes(StandardCharsets.UTF_8)),
        null);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Message<?>> sent = ArgumentCaptor.forClass(Message.class);
    verify(channel).send(sent.capture());
    Object payload = sent.getValue().getPayload();
    String json =
        payload instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : payload.toString();
    assertThat(json).isEqualTo("{\"type\":\"X\"}");
  }
}
