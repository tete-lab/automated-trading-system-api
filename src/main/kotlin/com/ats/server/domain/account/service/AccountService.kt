package com.ats.server.domain.account.service

import com.ats.server.domain.account.dto.AccountCreateReq
import com.ats.server.domain.account.dto.AccountRes
import com.ats.server.domain.account.dto.AccountUpdateReq
import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.member.repository.MemberRepository
import com.ats.server.global.crypto.SecretCipher
import com.ats.server.global.error.BadRequestException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

/** 모든 기능이 로그인한 회원 번호를 받아 그 회원의 계좌만 다룬다. */
@Service
@Transactional(readOnly = true)
class AccountService(
    private val accountRepository: MemberAccountRepository,
    private val memberRepository: MemberRepository,
    private val cipher: SecretCipher,
) {
    @Transactional
    fun createAccount(memberId: Long, req: AccountCreateReq): Long {
        val member = memberRepository.findById(memberId)
            .orElseThrow { BadRequestException("존재하지 않는 회원입니다.") }

        val account = MemberAccount(
            member = member,
            accountNum = req.accountNum.trim(),
            accountName = req.accountName?.trim(),
            apiKey = req.apiKey.toKey(),
            secretKey = req.secretKey.toKey(),
            buyRsi = req.buyRsi,
            sellRsi = req.sellRsi,
            isVirtual = req.isVirtual,
            isActive = req.isActive
        )
        return accountRepository.save(account).memberAccountId!!
    }

    fun getMyAccounts(memberId: Long): List<AccountRes> =
        accountRepository.findAllByMemberMemberId(memberId).map(::toRes)

    @Transactional
    fun updateAccount(memberId: Long, accountId: Long, req: AccountUpdateReq): AccountRes {
        val account = findMine(memberId, accountId)
        req.accountName?.let { account.accountName = it.trim() }
        req.apiKey.toKey()?.let { account.apiKey = it }
        req.secretKey.toKey()?.let { account.secretKey = it }
        req.buyRsi?.let { account.buyRsi = it }
        req.sellRsi?.let { account.sellRsi = it }
        req.isVirtual?.let { account.isVirtual = it }
        req.isActive?.let { account.isActive = it }
        return toRes(account)
    }

    @Transactional
    fun deleteAccount(memberId: Long, accountId: Long) {
        accountRepository.delete(findMine(memberId, accountId))
    }

    // 남의 계좌는 없는 계좌와 똑같이 404로 답한다.
    private fun findMine(memberId: Long, accountId: Long): MemberAccount =
        accountRepository.findByMemberAccountIdAndMemberMemberId(accountId, memberId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다.")

    private fun toRes(account: MemberAccount) = AccountRes(
        accountId = account.memberAccountId!!,
        accountNum = account.accountNum,
        accountName = account.accountName,
        isVirtual = account.isVirtual,
        isActive = account.isActive,
        buyRsi = account.buyRsi,
        sellRsi = account.sellRsi,
        hasApiKey = !account.apiKey.isNullOrBlank() && !account.secretKey.isNullOrBlank()
    )

    private fun String?.toKey(): String? = this?.trim()?.ifEmpty { null }?.also(cipher::requirePlainInput)
}
