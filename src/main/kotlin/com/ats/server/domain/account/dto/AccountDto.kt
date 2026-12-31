package com.ats.server.domain.account.dto

import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

class AccountCreateReq(
    @field:Schema(description = "계좌번호", example = "5000-1234-55")
    @field:NotBlank(message = "계좌번호를 입력하세요.")
    @field:Size(max = 20, message = "계좌번호는 20자까지입니다.")
    val accountNum: String,

    @field:Schema(description = "계좌 별칭", example = "키움 모의투자")
    @field:Size(max = 50, message = "계좌 이름은 50자까지입니다.")
    val accountName: String?,

    @field:Schema(description = "API Key")
    val apiKey: String?,
    @field:Schema(description = "Secret Key")
    val secretKey: String?,

    @field:Schema(description = "매수 RSI 기준 (기본 30)", example = "30")
    @field:Min(0) @field:Max(100)
    val buyRsi: Int = 30,

    @field:Schema(description = "매도 RSI 기준 (기본 70)", example = "70")
    @field:Min(0) @field:Max(100)
    val sellRsi: Int = 70,

    @field:Schema(description = "모의투자 여부 (Y/N)", example = "N")
    @field:Pattern(regexp = "[YN]")
    val isVirtual: String = "N",

    @field:Schema(description = "계좌 사용 여부 (Y/N)", example = "Y")
    @field:Pattern(regexp = "[YN]")
    val isActive: String = "Y"

)

// null인 항목은 바꾸지 않는다. API 키는 다시 보여주지 않으므로, 빈 칸으로 저장해도 기존 키가 유지된다.
class AccountUpdateReq(
    @field:Size(max = 50, message = "계좌 이름은 50자까지입니다.")
    val accountName: String? = null,
    val apiKey: String? = null,
    val secretKey: String? = null,
    @field:Min(0) @field:Max(100)
    val buyRsi: Int? = null,
    @field:Min(0) @field:Max(100)
    val sellRsi: Int? = null,
    @field:Pattern(regexp = "[YN]")
    val isVirtual: String? = null,
    @field:Pattern(regexp = "[YN]")
    val isActive: String? = null,
)

data class AccountRes(
    val accountId: Long,
    val accountNum: String,
    val accountName: String?,
    val isVirtual: String,
    val isActive: String,
    val buyRsi: Int,
    val sellRsi: Int,
    @field:Schema(description = "API 키가 등록되어 있는지 여부. 키 값은 돌려주지 않습니다.")
    val hasApiKey: Boolean,
)
