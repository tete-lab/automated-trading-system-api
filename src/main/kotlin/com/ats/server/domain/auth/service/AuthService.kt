package com.ats.server.domain.auth.service

import com.ats.server.domain.auth.dto.LoginReq
import com.ats.server.domain.auth.dto.LoginRes
import com.ats.server.domain.member.repository.MemberRepository
import com.ats.server.global.security.JwtService
import com.ats.server.global.security.LoginAttemptLimiter
import com.ats.server.global.security.isPasswordHash
import org.springframework.http.HttpStatus
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest
import java.time.LocalDateTime

@Service
class AuthService(
    private val memberRepository: MemberRepository,
    private val passwordEncoder: PasswordEncoder,
    private val jwtService: JwtService,
    private val attemptLimiter: LoginAttemptLimiter,
) {
    // 없는 이메일이어도 같은 시간이 걸리게 해서, 가입 여부를 추측하지 못하게 한다.
    private val dummyHash = passwordEncoder.encode("no-such-member")

    @Transactional
    fun login(req: LoginReq): LoginRes {
        val member = memberRepository.findByEmail(req.email.trim())
        // DB는 대소문자나 악센트가 다른 이메일도 같은 회원으로 찾는다. 글자를 바꿔 제한을 피하지 못하게 회원 번호로 센다.
        val attemptKey = member?.let { "member:${it.memberId}" } ?: "email:${req.email.trim().lowercase()}"
        if (attemptLimiter.isBlocked(attemptKey)) {
            throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "로그인을 여러 번 실패했습니다. 5분 뒤에 다시 시도하세요.")
        }
        if (!matches(req.password, member?.password)) {
            attemptLimiter.recordFailure(attemptKey)
            throw ResponseStatusException(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 맞지 않습니다.")
        }
        member!!
        attemptLimiter.reset(attemptKey)
        // 예전 평문 비밀번호는 로그인에 성공했을 때 해시로 바꾼다.
        if (!isPasswordHash(member.password)) member.password = passwordEncoder.encode(req.password)
        member.loginFailCount = 0
        member.lastLoginAt = LocalDateTime.now()

        val jwt = jwtService.issue(member.memberId!!)
        return LoginRes(jwt.value, jwt.expiresAt)
    }

    private fun matches(raw: String, stored: String?): Boolean = when {
        stored == null -> {
            passwordEncoder.matches(raw, dummyHash)
            false
        }
        isPasswordHash(stored) -> passwordEncoder.matches(raw, stored)
        else -> MessageDigest.isEqual(raw.toByteArray(), stored.toByteArray())
    }
}
