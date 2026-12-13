package io.github.seadmustafa.polyglotbank.payment.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Turns on the saga recovery schedule; tests switch it off and call the job directly. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "polyglot-bank.saga.recovery.enabled", havingValue = "true", matchIfMissing = true)
class SchedulingConfiguration {}
