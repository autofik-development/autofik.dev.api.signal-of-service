package com.autofik.sos.config;

import com.autofik.sos.redis.UserFrameRelay;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** Subscribes this pod to the user-frame channel; see {@link UserFrameRelay}. */
@Configuration
@RequiredArgsConstructor
@Slf4j
public class UserFrameRelayConfig {

  private final RedisConnectionFactory redisConnectionFactory;
  private final UserFrameRelay userFrameRelay;

  @Bean
  public RedisMessageListenerContainer redisUserFrameListenerContainer() {
    RedisMessageListenerContainer container = new RedisMessageListenerContainer();
    container.setConnectionFactory(redisConnectionFactory);
    container.addMessageListener(userFrameRelay, new ChannelTopic(UserFrameRelay.CHANNEL));

    // One dispatch thread keeps frames in the order they were published (the default executor
    // starts a thread per message). The blocking subscription loop needs its own executor, or it
    // would occupy that one thread.
    ThreadPoolTaskExecutor dispatch = new ThreadPoolTaskExecutor();
    dispatch.setCorePoolSize(1);
    dispatch.setMaxPoolSize(1);
    dispatch.setThreadNamePrefix("user-frame-relay-");
    dispatch.initialize();
    container.setTaskExecutor(dispatch);
    container.setSubscriptionExecutor(new SimpleAsyncTaskExecutor("user-frame-subscription-"));

    // While Redis is down pushes are sent locally (UserFrameRelay), so only log.
    container.setErrorHandler(
        e -> log.error("Redis user-frame listener error (local send active): {}", e.getMessage()));
    return container;
  }
}
