package com.ats.server.domain.auth.controller

import com.ats.server.domain.auth.dto.LoginReq
import com.ats.server.domain.auth.dto.LoginRes
import com.ats.server.domain.auth.service.AuthService
import com.ats.server.domain.member.dto.MemberRes
import com.ats.server.domain.member.service.MemberService
import com.ats.server.global.security.CurrentMemberId
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@Tag(name = "00. 로그인 (Auth)", description = "로그인과 내 정보")
@RestController
@RequestMapping("/api/v1/auth")
class AuthController(
    private val authService: AuthService,
    private val memberService: MemberService,
) {
    @Operation(summary = "로그인", description = "성공하면 8시간 동안 쓸 수 있는 토큰을 돌려줍니다.")
    @PostMapping("/login")
    fun login(@Valid @RequestBody req: LoginReq): LoginRes = authService.login(req)

    @Operation(summary = "내 정보")
    @GetMapping("/me")
    fun me(@Parameter(hidden = true) @CurrentMemberId memberId: Long): MemberRes = memberService.getMember(memberId)
}
