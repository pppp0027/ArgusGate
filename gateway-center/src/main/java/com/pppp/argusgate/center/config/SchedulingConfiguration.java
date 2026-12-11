package com.pppp.argusgate.center.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Scheduling can be switched off so tests drive the worker deterministically. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "argusgate.center.publish", name = "scheduling-enabled",
        havingValue = "true", matchIfMissing = true)
public class SchedulingConfiguration {
}
