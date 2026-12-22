package app.auth.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Binds the per-account sign-in throttle settings and runs its scheduled purge of expired counters. */
@Configuration
@EnableScheduling
@EnableConfigurationProperties(LoginThrottleProperties.class)
public class LoginThrottleConfig {
}
