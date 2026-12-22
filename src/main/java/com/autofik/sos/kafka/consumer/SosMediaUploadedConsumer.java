package com.autofik.sos.kafka.consumer;

import com.autofik.sos.config.KafkaConfig;
import com.autofik.sos.dto.event.SosMediaUploadedEvent;
import com.autofik.sos.redis.UserFrameRelay;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class SosMediaUploadedConsumer {

  // One pod of the shared consumer group gets each record; the relay reaches every pod's sockets.
  private final UserFrameRelay frameRelay;

  @KafkaListener(
      topics = KafkaConfig.TOPIC_SOS_MEDIA_UPLOADED,
      groupId = "${spring.kafka.consumer.group-id}",
      containerFactory = "mediaUploadedListenerContainerFactory")
  public void consume(SosMediaUploadedEvent event) {
    // A null record (tombstone, or a payload that failed to deserialize) has nothing to relay.
    // Throwing here would only make the container retry the same record.
    if (event == null) {
      log.warn("Ignoring null media-uploaded record");
      return;
    }
    try {
      frameRelay.sendToTopic("/topic/sos/" + event.sosId() + "/media", event);
    } catch (Exception e) {
      log.error(
          "Failed to relay media upload event to WebSocket sosId={} mediaId={}: {}",
          event.sosId(),
          event.mediaId(),
          e.getMessage());
    }
  }
}
