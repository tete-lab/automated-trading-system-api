package com.ats.server.security

import com.ats.server.domain.auth.dto.LoginReq
import com.ats.server.domain.auth.service.AuthService
import com.ats.server.domain.member.entity.Member
import com.ats.server.domain.member.repository.MemberRepository
import com.ats.server.global.security.JwtService
import com.ats.server.global.security.LoginAttemptLimiter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.web.server.ResponseStatusException
import kotlin.test.assertEquals

/** MySQL의 기본 정렬 규칙(악센트, 대소문자 무시)처럼, 글자가 달라도 같은 회원이 조회되는 상황을 흉내 낸다. */
class LoginLimitBypassTest {
    @Test
    fun `이메일 글자를 바꿔도 같은 회원이면 로그인 제한을 피할 수 없다`() {
        val members = mock(MemberRepository::class.java)
        `when`(members.findByEmail(anyString())).thenReturn(Member(memberId = 1, email = "a@test.dev", password = "right-password", name = "a"))
        val auth = AuthService(members, BCryptPasswordEncoder(4), mock(JwtService::class.java), LoginAttemptLimiter())
        fun status(email: String) = assertThrows<ResponseStatusException> { auth.login(LoginReq(email, "wrong")) }.statusCode

        listOf("a@test.dev", "á@test.dev", "à@test.dev", "Ä@test.dev", "ａ@test.dev").forEach { assertEquals(HttpStatus.UNAUTHORIZED, status(it)) }

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, status("â@test.dev"))
    }
}
