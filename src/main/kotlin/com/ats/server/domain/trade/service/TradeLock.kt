package com.ats.server.domain.trade.service

import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.trade.entity.TradeSetting
import com.ats.server.domain.trade.repository.TradeSettingRepository
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

/** 자동매매 데이터를 바꾸는 모든 작업이 계좌마다 하나씩 차례로 실행되게 한다. */
@Component
class TradeLock(
    private val settings: TradeSettingRepository,
    private val accounts: MemberAccountRepository,
    private val entityManager: EntityManager,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /**
     * 새 트랜잭션에서 설정 행을 잠그고 block을 실행한다. block 안에서 읽는 값은 모두 잠근 뒤의 최신 값이다.
     * 계좌 행도 고치면 withAccount를 켠다. 계좌 수정 화면과 같은 순서(계좌, 설정)로 잠근다.
     */
    fun <T> run(accountId: Long, withAccount: Boolean = false, block: (TradeSetting?) -> T): T {
        var result: Result<T>? = null
        transaction.executeWithoutResult {
            // 새 트랜잭션이어도 앞에서 읽은 객체를 물려받을 수 있다. 그러면 잠근 뒤에도 옛 값이 나오므로 먼저 비운다.
            entityManager.clear()
            if (withAccount) accounts.lock(accountId)
            result = Result.success(block(settings.lock(accountId)))
        }
        return result!!.getOrThrow()
    }
}
