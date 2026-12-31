package com.ats.server.domain.token.dto

import com.ats.server.domain.token.entity.Token
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDateTime

data class TokenFindReq(
    @field:Schema(description = "회원아이디(NULL이면 SYS_CONFIG)")
    val memberId: String? = null,
    val apiName: String? = null
)

/** 관리자 화면용. 토큰 값은 넣지 않는다. */
data class TokenStatusRes(
    val apiName: String?,
    @field:Schema(description = "만료일시")
    val expiredDt: LocalDateTime
)

/** 서버 안에서만 쓴다. 컨트롤러 응답으로 내보내지 않는다. */
data class TokenRes(
    @field:Schema(description = "Access Token")
    val token: String,

    @field:Schema(description = "Token Type (Bearer 등)")
    val tokenType: String,

    @field:Schema(description = "만료일시")
    val expiredDt: LocalDateTime,

    @field:Schema(description = "api name")
    val apiName: String? = null
) {
    // Entity -> DTO 변환 편의 메서드 (Companion Object)
    companion object {
        fun from(entity: Token): TokenRes {
            return TokenRes(
                token = entity.token,
                tokenType = entity.tokenType,
                expiredDt = entity.expiredDt,
                apiName = entity.apiName
            )
        }
    }
}