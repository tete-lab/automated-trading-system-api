package com.ats.server.domain.token.service

import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.token.dto.TokenRes
import com.ats.server.domain.token.entity.Token
import com.ats.server.domain.token.repository.TokenRepository
import com.ats.server.global.error.BadRequestException
import com.ats.server.infra.kiwoom.client.KiwoomClient
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** 회원 계좌의 키움 토큰. 다른 계좌나 바꾸기 전 키로 받은 토큰이 섞이지 않게 계좌 번호로만 찾는다. */
@Service
class AccountTokenService(
    private val tokens: TokenRepository,
    private val accounts: MemberAccountRepository,
    private val kiwoom: KiwoomClient,
    private val json: ObjectMapper,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val newTransaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /**
     * 유효한 토큰을 돌려준다. 만료가 1시간 안쪽이면 새로 발급한다.
     * 계좌 행을 잠그고 키를 다시 읽는다. 키를 바꾸는 중에 예전 키로 받은 토큰이 저장되는 것을 막는다.
     */
    fun get(accountId: Long): TokenRes = newTransaction.execute {
        val account = accounts.lock(accountId) ?: throw BadRequestException("계좌를 찾을 수 없습니다.")
        val saved = tokens.findAllByApiNameAndAccountIdOrderByCreatedAtDesc(Broker.KIWOOM.name, accountId)
        saved.firstOrNull()?.takeIf { it.expiredDt.isAfter(LocalDateTime.now().plusHours(1)) }?.let(TokenRes::from)
            ?: run {
                tokens.deleteAll(saved)
                TokenRes.from(tokens.save(issue(account)))
            }
    }!!

    /** 증권사가 토큰을 거부했을 때, 다음 요청에서 새로 받도록 지운다. */
    fun forget(accountId: Long) = newTransaction.executeWithoutResult {
        accounts.lock(accountId)
        tokens.deleteAll(tokens.findAllByApiNameAndAccountIdOrderByCreatedAtDesc(Broker.KIWOOM.name, accountId))
    }

    /**
     * 계좌의 키를 바꾸거나 계좌를 지울 때, 계좌 행을 잠근 트랜잭션 안에서 부른다. 바꾸기 전 키를 넘겨야 증권사에도 폐기를 요청할 수 있다.
     * DB에서는 같은 트랜잭션에서 지우고, 증권사 폐기 요청은 저장이 끝난 뒤에 보낸다.
     */
    fun discard(accountId: Long, oldKeys: AppKeys?, virtual: Boolean) {
        val old = tokens.findAllByApiNameAndAccountIdOrderByCreatedAtDesc(Broker.KIWOOM.name, accountId)
        tokens.deleteAll(old)
        if (oldKeys == null || old.isEmpty()) return
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun afterCommit() = old.filter { it.expiredDt.isAfter(LocalDateTime.now()) }.forEach {
                try {
                    kiwoom.revokeToken(oldKeys.appKey, oldKeys.secretKey, it.token, virtual)
                } catch (e: Exception) {
                    log.warn("바꾸기 전 키움 토큰 폐기 실패. 최대 24시간 뒤 만료됩니다: ${e.javaClass.simpleName}")
                }
            }
        })
    }

    private fun issue(account: MemberAccount): Token {
        val appKey = account.apiKey
        val secretKey = account.secretKey
        if (appKey.isNullOrBlank() || secretKey.isNullOrBlank()) throw BadRequestException("계좌에 키움 API 키가 등록되어 있지 않습니다.")
        val node = json.readTree(kiwoom.issueToken(appKey, secretKey, account.isVirtual == "Y").body)
        val token = node.path("token").asText()
        val expires = node.path("expires_dt").asText()
        check(token.isNotBlank() && expires.isNotBlank()) { "키움 토큰 발급에 실패했습니다. 등록한 앱 키와 모의투자 여부, 허용 IP를 확인하세요." }
        return Token(
            token = token,
            tokenType = "Bearer",
            expiredDt = LocalDateTime.parse(expires, DateTimeFormatter.ofPattern("yyyyMMddHHmmss")),
            apiName = Broker.KIWOOM.name,
            memberId = account.member.memberId.toString(),
            accountId = account.memberAccountId,
        )
    }
}
