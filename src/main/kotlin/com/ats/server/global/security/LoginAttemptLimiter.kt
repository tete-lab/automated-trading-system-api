package com.ats.server.global.security

import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 같은 이메일로 5번 틀리면 5분 동안 로그인을 막는다. 서버가 한 대라서 메모리에만 둔다. */
@Component
class LoginAttemptLimiter {
    internal var clock: Clock = Clock.systemUTC()

    private data class Attempts(val count: Int, val last: Instant)

    private val attempts = object : LinkedHashMap<String, Attempts>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Attempts>) = size > MAX_TRACKED
    }

    @Synchronized
    fun isBlocked(email: String): Boolean {
        val found = attempts[key(email)] ?: return false
        if (found.last.plus(WINDOW).isBefore(clock.instant())) {
            attempts.remove(key(email))
            return false
        }
        return found.count >= MAX_FAILURES
    }

    @Synchronized
    fun recordFailure(email: String) {
        val previous = attempts[key(email)]?.count ?: 0
        attempts[key(email)] = Attempts(previous + 1, clock.instant())
    }

    @Synchronized
    fun reset(email: String) {
        attempts.remove(key(email))
    }

    private fun key(email: String) = email.trim().lowercase()

    companion object {
        const val MAX_FAILURES = 5
        private const val MAX_TRACKED = 10_000
        val WINDOW: Duration = Duration.ofMinutes(5)
    }
}
