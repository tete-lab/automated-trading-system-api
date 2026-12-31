package com.ats.server.domain.account.service

import com.ats.server.domain.account.dto.AccountCreateReq
import com.ats.server.domain.account.dto.AccountRes
import com.ats.server.domain.account.dto.AccountUpdateReq
import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.member.repository.MemberRepository
import com.ats.server.domain.token.service.AccountTokenService
import com.ats.server.domain.token.service.AppKeys
import com.ats.server.domain.trade.service.TradeAccountCleaner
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
    private val accountTokens: AccountTokenService,
    private val tradeAccounts: TradeAccountCleaner
) {
    @Transactional
    fun createAccount(memberId: Long, req: AccountCreateReq): Long {
        val member = memberRepository.findById(memberId)
            .orElseThrow { BadRequestException("존재하지 않는 회원입니다.") }

        val account = MemberAccount(
            member = member,
            accountNum = req.accountNum.trim(),
            accountName = req.accountName?.trim(),
            apiKey = req.apiKey.blankToNull(),
            secretKey = req.secretKey.blankToNull(),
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
        val account = findMineForUpdate(memberId, accountId)
        val oldKeys = account.keys()
        val oldVirtual = account.isVirtual
        req.accountName?.let { account.accountName = it.trim() }
        req.apiKey.blankToNull()?.let { account.apiKey = it }
        req.secretKey.blankToNull()?.let { account.secretKey = it }
        req.buyRsi?.let { account.buyRsi = it }
        req.sellRsi?.let { account.sellRsi = it }
        req.isVirtual?.let { account.isVirtual = it }
        req.isActive?.let { account.isActive = it }
        if (account.keys() != oldKeys || account.isVirtual != oldVirtual) {
            // 다른 증권사 계좌가 될 수 있으므로 예전 토큰과 잔고를 버리고 자동매매를 끈다.
            tradeAccounts.requireNoOpenOrders(accountId, "키를 바꾸기")
            accountTokens.discard(accountId, oldKeys, oldVirtual == "Y")
            tradeAccounts.onBrokerAccountChanged(accountId)
        } else if (account.isActive != "Y") {
            tradeAccounts.turnOff(accountId, "계좌를 비활성화해 자동매매를 껐습니다.")
        }
        return toRes(account)
    }

    @Transactional
    fun deleteAccount(memberId: Long, accountId: Long) {
        val account = findMineForUpdate(memberId, accountId)
        tradeAccounts.requireNoOpenOrders(accountId, "계좌를 지우기")
        accountTokens.discard(accountId, account.keys(), account.isVirtual == "Y")
        tradeAccounts.onAccountDeleted(accountId)
        accountRepository.delete(account)
    }

    private fun findMineForUpdate(memberId: Long, accountId: Long): MemberAccount {
        // 잠근 뒤에 읽어야 다른 요청이 방금 바꾼 값을 놓치지 않는다.
        return accountRepository.lock(accountId)?.takeIf { it.member.memberId == memberId } ?: throw notFound()
    }

    private fun MemberAccount.keys(): AppKeys? {
        return AppKeys(apiKey ?: return null, secretKey ?: return null)
    }

    // 남의 계좌는 없는 계좌와 똑같이 404로 답한다.
    private fun findMine(memberId: Long, accountId: Long): MemberAccount =
        accountRepository.findByMemberAccountIdAndMemberMemberId(accountId, memberId)
            ?: throw notFound()

    private fun notFound() = ResponseStatusException(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다.")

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

    private fun String?.blankToNull(): String? = this?.trim()?.ifEmpty { null }
}
