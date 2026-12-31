package com.bookfriend.gateway.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Enables scheduled jobs (hold sweeper; later outbox relay, period grants, reconciliation). */
@Configuration
@EnableScheduling
public class SchedulingConfig {}
