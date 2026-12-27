package com.autofik.sos.service.impl;

import com.autofik.sos.repository.BidSosRepository;
import com.autofik.sos.repository.MechanicRepository;
import com.autofik.sos.repository.SosRequestRepository;
import com.uber.h3core.H3Core;
import jakarta.persistence.EntityNotFoundException;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * The database half of a mechanic location ping.
 *
 * <p>Kept in its own bean so the broadcast half — a Google call, a Redis publish and a Kafka
 * fallback — runs with no Postgres connection checked out. Not transactional itself: a ping inside
 * the throttle window touches no table, and the one write is a single statement that carries its
 * own transaction (MechanicRepository#updateLocation).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class MechanicLocationWriter {

  // Must stay 7 unless every stored current_h3_index is recomputed — see sos.h3.resolution.
  @Value("${sos.h3.resolution}")
  private int h3Resolution;

  private static final H3Core H3;

  static {
    try {
      H3 = H3Core.newInstance();
    } catch (IOException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final String PG_SYNC_KEY_PREFIX = "mechanic:pg-sync:";

  // Two persisted pings further apart than this are a bad fix, not driving: 3 km in one sync window
  // is over 1,000 km/h. ponytail: a fixed bound; make it a property if the sync window grows.
  private static final double MAX_STEP_M = 3000;

  @Value("${sos.location.pg-sync-seconds}")
  private int pgSyncSeconds;

  // A persisted ping this far from the previous one counts as the mechanic having moved.
  @Value("${sos.location.moved-threshold-meters}")
  private int movedThresholdMeters;

  private final MechanicRepository mechanicRepository;
  private final BidSosRepository bidSosRepository;
  private final SosRequestRepository sosRequestRepository;
  private final StringRedisTemplate redisTemplate;
  private final RedisHealthGate redisGate;

  // Per-instance throttle used only while Redis is down, so an outage still writes Postgres once
  // per window per mechanic instead of on every ping. ponytail: one entry per mechanic that
  // pinged during an outage, never evicted; the fleet size bounds it.
  private final ConcurrentHashMap<UUID, Long> localLastPersist = new ConcurrentHashMap<>();

  /**
   * Persists the ping (subject to the throttle) and works out which SOS, if any, this position
   * should be broadcast on.
   *
   * @param sosId supplied by the caller when known. It is only trusted when the mechanic holds the
   *     accepted bid on that live SOS; otherwise it is ignored, so a mechanic cannot publish
   *     positions or trigger billed route lookups on someone else's ticket
   * @return the SOS to broadcast on, or null when the mechanic has no active job
   */
  public UUID persistAndResolveSos(UUID mechanicId, double lat, double lng, UUID sosId) {
    Write write = writeLocation(mechanicId, lat, lng, sosId);

    if (sosId != null && bidSosRepository.isAssignedToActiveJob(mechanicId, sosId)) return sosId;

    // No sosId supplied (app restart, reconnect, older client). Resolve the active job here so
    // a mechanic mid-drive keeps broadcasting instead of the customer's map silently freezing.
    // Gated on `persisted` so idle mechanics — the large majority, pinging only to stay
    // discoverable — don't run this query on every ping just to learn they have no active job.
    if (!write.persisted()) return null;

    // Already looked up before the write (see writeLocation): the job is the same one.
    if (write.jobLookedUp()) return write.activeSos();
    return findActiveSos(mechanicId);
  }

  private UUID findActiveSos(UUID mechanicId) {
    return bidSosRepository
        .findActiveJob(mechanicId)
        .map(bid -> bid.getSosRequest().getSosId())
        .orElse(null);
  }

  /**
   * What a ping did. {@code activeSos} is only filled when the job was looked up during the write
   * ({@code jobLookedUp}), which happens for a persisted ping that named no ticket.
   */
  private record Write(boolean persisted, UUID activeSos, boolean jobLookedUp) {
    static final Write NOT_PERSISTED = new Write(false, null, false);
  }

  // Postgres is the durable store. Redis throttle key limits writes to once per pgSyncSeconds.
  // When Redis is down the throttle key is unavailable, so the same once-per-window throttle is
  // kept in-process (RedisHealthGate skips Redis after a failure instead of waiting out its
  // timeout on every ping).
  // Returns true when this ping actually wrote to Postgres, letting callers hang other
  // per-interval work off the same throttle.
  private Write writeLocation(UUID mechanicId, double lat, double lng, UUID sosId) {
    String key = PG_SYNC_KEY_PREFIX + mechanicId;
    boolean claimed = false;
    boolean shouldPersist;
    if (redisGate.isDown()) {
      shouldPersist = claimLocally(mechanicId);
    } else {
      try {
        claimed =
            Boolean.TRUE.equals(
                redisTemplate
                    .opsForValue()
                    .setIfAbsent(key, "1", Duration.ofSeconds(pgSyncSeconds)));
        shouldPersist = claimed;
      } catch (Exception e) {
        redisGate.markDown();
        log.warn(
            "Redis unavailable for mechanic {}, throttling in-process: {}",
            mechanicId,
            e.getMessage());
        shouldPersist = claimLocally(mechanicId);
      }
    }

    // Inside the window the last persisted ping stands. Only a ping that was persisted can have
    // claimed the key, so the mechanic existed a moment ago and needs no second look.
    if (!shouldPersist) return Write.NOT_PERSISTED;

    // Before the new position is stored: the distance is measured from the old one. Most pings
    // are the plain "I am online" kind with no ticket, so the job is looked up here for them (the
    // same lookup the caller would run right after; its answer is handed back, not asked twice).
    // The statement itself checks the mechanic holds that ticket and it is ON_THE_WAY. A failure
    // here must not lose the ping.
    UUID jobSos = sosId;
    boolean jobLookedUp = false;
    if (jobSos == null) {
      jobSos = findActiveSos(mechanicId);
      jobLookedUp = true;
    }
    if (jobSos != null) addTravelled(mechanicId, jobSos, lat, lng);

    int updated =
        mechanicRepository.updateLocation(
            mechanicId,
            lat,
            lng,
            H3.geoToH3Address(lat, lng, h3Resolution),
            movedThresholdMeters,
            LocalDateTime.now());
    if (updated == 0) {
      // An unknown mechanic must not be throttled into a 204: the next ping tries again.
      localLastPersist.remove(mechanicId);
      if (claimed) releaseThrottle(key);
      throw new EntityNotFoundException("Mechanic not found: " + mechanicId);
    }
    return new Write(true, jobLookedUp ? jobSos : null, jobLookedUp);
  }

  private void addTravelled(UUID mechanicId, UUID sosId, double lat, double lng) {
    try {
      sosRequestRepository.addTravelled(
          sosId, mechanicId, lat, lng, movedThresholdMeters, MAX_STEP_M);
    } catch (RuntimeException e) {
      log.warn("Could not add travelled distance for SOS {}: {}", sosId, e.getMessage());
    }
  }

  private boolean claimLocally(UUID mechanicId) {
    long now = System.nanoTime();
    long windowNanos = Duration.ofSeconds(pgSyncSeconds).toNanos();
    boolean[] won = {false};
    localLastPersist.compute(
        mechanicId,
        (id, last) -> {
          if (last != null && now - last < windowNanos) return last;
          won[0] = true;
          return now;
        });
    return won[0];
  }

  private void releaseThrottle(String key) {
    if (redisGate.isDown()) return;
    try {
      redisTemplate.delete(key);
    } catch (Exception e) {
      redisGate.markDown();
      log.warn("Could not release {}: {}", key, e.getMessage());
    }
  }
}
