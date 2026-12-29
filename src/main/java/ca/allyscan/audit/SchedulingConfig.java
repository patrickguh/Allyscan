package ca.allyscan.audit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Turns on the background jobs (scan worker, cleanup). Tests turn them off, so nothing takes a test's jobs. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "allyscan.background-jobs", matchIfMissing = true)
public class SchedulingConfig { }
