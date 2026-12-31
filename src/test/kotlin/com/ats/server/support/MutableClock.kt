package com.ats.server.support

import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class MutableClock(@Volatile var now: LocalDateTime) : Clock() {
    private val seoul = ZoneId.of("Asia/Seoul")
    override fun getZone(): ZoneId = seoul
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = now.atZone(seoul).toInstant()
}
