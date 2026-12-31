package com.ats.server.domain.auth.dto

import jakarta.validation.constraints.NotBlank
import java.time.Instant

class LoginReq(
    @field:NotBlank(message = "이메일을 입력하세요.")
    val email: String,
    @field:NotBlank(message = "비밀번호를 입력하세요.")
    val password: String,
)

class LoginRes(
    val accessToken: String,
    val expiresAt: Instant,
)
