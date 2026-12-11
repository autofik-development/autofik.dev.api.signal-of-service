package com.autofik.sos.config;

import java.util.Optional;
import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Configures the TaskScheduler bean used by SosServiceImpl to schedule per-SOS bidding expiry
 * tasks. Each new SOS request schedules one future task to auto-expire it if no bid is accepted in
 * time.
 */
@Configuration
@EnableScheduling // Required to activate Spring's @Scheduled and TaskScheduler support
// Ceiling on a lock whose pod died mid-sweep. A sweep that runs longer lets another pod start;
// that is safe, each ticket is re-checked under its row lock.
@EnableSchedulerLock(defaultLockAtMostFor = "PT5M", proxyTargetClass = true)
public class SchedulerConfig {

  // Every per-ticket expiry timer and every @Scheduled sweep (expiry, completion, no-show) runs on
  // this pool. A mass expiry makes the sweep work through hundreds of tickets one after another.
  @Value("${sos.scheduler.pool-size}")
  private int poolSize;

  @Bean
  public TaskScheduler taskScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(poolSize);
    // Named prefix makes expiry threads easy to identify in logs and thread dumps
    scheduler.setThreadNamePrefix("sos-expiry-");
    return scheduler;
  }

  @Bean
  public TaskScheduler heartbeatTaskScheduler() {
    ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    scheduler.setPoolSize(1);
    scheduler.setThreadNamePrefix("stomp-heartbeat");
    return scheduler;
  }

  /** Keeps each sweep on one pod at a time. Needs the {@code shedlock} table (Flyway V10). */
  @Bean
  @Profile("!test")
  public LockProvider lockProvider(DataSource dataSource) {
    return new JdbcTemplateLockProvider(
        JdbcTemplateLockProvider.Configuration.builder()
            .withJdbcTemplate(new JdbcTemplate(dataSource))
            .usingDbTime() // the DB clock, so pod clock drift cannot break the lock
            .build());
  }

  /**
   * Tests call the sweeps directly, more than once. A real lock held for the whole sweep interval
   * would skip every call after the first.
   */
  @Bean
  @Profile("test")
  public LockProvider noLockProvider() {
    return lockConfiguration -> Optional.of(() -> {});
  }
}
