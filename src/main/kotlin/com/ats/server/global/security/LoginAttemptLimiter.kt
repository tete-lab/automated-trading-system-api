package com.ats.server.global.security

import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 같은 대상(회원, 없는 회원이면 이메일)으로 5번 틀리면 5분 동안 로그인을 막는다. 서버가 한 대라서 메모리에만 둔다. */
@Component
class LoginAttemptLimiter {
    internal var clock: Clock = Clock.systemUTC()

    private data class Attempts(val count: Int, val last: Instant)

    private val attempts = object : LinkedHashMap<String, Attempts>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Attempts>) = size > MAX_TRACKED
    }

    @Synchronized
    fun isBlocked(key: String): Boolean {
        val found = attempts[key] ?: return false
        if (found.last.plus(WINDOW).isBefore(clock.instant())) {
            attempts.remove(key)
            return false
        }
        return found.count >= MAX_FAILURES
    }

    @Synchronized
    fun recordFailure(key: String) {
        val previous = attempts[key]?.count ?: 0
        attempts[key] = Attempts(previous + 1, clock.instant())
    }

    @Synchronized
    fun reset(key: String) {
        attempts.remove(key)
    }

    companion object {
        const val MAX_FAILURES = 5
        private const val MAX_TRACKED = 10_000
        val WINDOW: Duration = Duration.ofMinutes(5)
    }
}
