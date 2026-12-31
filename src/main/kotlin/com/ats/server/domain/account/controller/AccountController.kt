package com.ats.server.domain.account.controller

import com.ats.server.domain.account.dto.AccountCreateReq
import com.ats.server.domain.account.dto.AccountRes
import com.ats.server.domain.account.dto.AccountUpdateReq
import com.ats.server.domain.account.service.AccountService
import com.ats.server.global.security.CurrentMemberId
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@Tag(name = "03. 계좌 (Account)", description = "로그인한 회원 본인의 주식 계좌 관리")
@RestController
@RequestMapping("/api/v1/accounts")
class AccountController(
    private val accountService: AccountService
) {

    @Operation(summary = "내 계좌 등록")
    @PostMapping
    fun createAccount(
        @Parameter(hidden = true) @CurrentMemberId memberId: Long,
        @Valid @RequestBody req: AccountCreateReq
    ): ResponseEntity<Long> {
        return ResponseEntity.status(HttpStatus.CREATED).body(accountService.createAccount(memberId, req))
    }

    @Operation(summary = "내 계좌 목록", description = "API 키 값은 돌려주지 않고 등록 여부만 알려줍니다.")
    @GetMapping
    fun getMyAccounts(@Parameter(hidden = true) @CurrentMemberId memberId: Long): List<AccountRes> =
        accountService.getMyAccounts(memberId)

    @Operation(summary = "내 계좌 수정", description = "보내지 않은 항목은 그대로 둡니다.")
    @PutMapping("/{accountId}")
    fun updateAccount(
        @Parameter(hidden = true) @CurrentMemberId memberId: Long,
        @PathVariable accountId: Long,
        @Valid @RequestBody req: AccountUpdateReq
    ): AccountRes = accountService.updateAccount(memberId, accountId, req)

    @Operation(summary = "내 계좌 삭제")
    @DeleteMapping("/{accountId}")
    fun deleteAccount(
        @Parameter(hidden = true) @CurrentMemberId memberId: Long,
        @PathVariable accountId: Long
    ): ResponseEntity<Void> {
        accountService.deleteAccount(memberId, accountId)
        return ResponseEntity.noContent().build()
    }
}
