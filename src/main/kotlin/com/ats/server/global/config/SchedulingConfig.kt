package com.ats.server.global.config

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/** 예약 수집과 메일. 로컬과 테스트에서는 ats.scheduler.enabled=false 로 끈다. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = ["ats.scheduler.enabled"], havingValue = "true", matchIfMissing = true)
class SchedulingConfig
