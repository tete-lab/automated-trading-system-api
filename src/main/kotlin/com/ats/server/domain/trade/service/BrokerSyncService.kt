package com.ats.server.domain.trade.service

import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.token.service.AccountTokenService
import com.ats.server.domain.trade.entity.BrokerBalance
import com.ats.server.domain.trade.entity.BrokerHolding
import com.ats.server.domain.trade.entity.BrokerOrder
import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.repository.BrokerBalanceRepository
import com.ats.server.domain.trade.repository.BrokerHoldingRepository
import com.ats.server.domain.trade.repository.BrokerOrderRepository
import com.ats.server.domain.trade.repository.TradeOrderRepository
import com.ats.server.domain.trade.repository.TradeSettingRepository
import com.ats.server.domain.trade.rule.OrderReconciler
import com.ats.server.infra.kiwoom.client.KiwoomBalance
import com.ats.server.infra.kiwoom.client.KiwoomDeposit
import com.ats.server.infra.kiwoom.client.KiwoomOrderRow
import com.ats.server.infra.kiwoom.client.KiwoomReadException
import com.ats.server.infra.kiwoom.client.KiwoomSession
import com.ats.server.infra.kiwoom.client.KiwoomTradeClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime

class BrokerState(val deposit: KiwoomDeposit, val balance: KiwoomBalance)

/** 키움에서 잔고, 보유 종목, 주문과 체결을 가져와 저장하고 자동매매 주문의 상태를 맞춘다. 조회만 한다. */
@Service
class BrokerSyncService(
    private val accounts: MemberAccountRepository,
    private val tokens: AccountTokenService,
    private val kiwoom: KiwoomTradeClient,
    private val balances: BrokerBalanceRepository,
    private val holdings: BrokerHoldingRepository,
    private val brokerOrders: BrokerOrderRepository,
    private val tradeOrders: TradeOrderRepository,
    private val settings: TradeSettingRepository,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /** 실패하면 이유를 저장하고 null을 돌려준다. 마지막으로 성공한 잔고는 지우지 않는다. */
    fun sync(accountId: Long): BrokerState? {
        val account = accounts.findById(accountId).orElse(null) ?: return null
        return try {
            fetchAndSave(account)
        } catch (e: Exception) {
            log.warn("키움 동기화 실패 (계좌 $accountId): ${e.javaClass.simpleName} ${e.message?.take(200)}")
            val message = if (e is KiwoomReadException || e is IllegalStateException || e is IllegalArgumentException) e.message!! else "키움에 연결하지 못했습니다. (${e.javaClass.simpleName})"
            transaction.executeWithoutResult {
                val row = balances.findById(accountId).orElseGet { BrokerBalance(accountId) }
                row.errorMessage = message.take(500)
                row.errorAt = LocalDateTime.now(clock)
                balances.save(row)
            }
            null
        }
    }

    fun session(account: MemberAccount): KiwoomSession =
        KiwoomSession(account.memberAccountId!!, account.isVirtual == "Y", tokens.get(account.memberAccountId!!).token)

    private fun fetchAndSave(account: MemberAccount): BrokerState {
        val accountId = account.memberAccountId!!
        val today = LocalDate.now(clock)
        // 지난 날에 끝나지 않은 주문도 그날 내역으로 마무리한다.
        val dates = tradeOrders.findAllByAccountIdAndStatusIn(accountId, OrderStatus.entries.filter { it.open })
            .filter { it.mode.sendsOrders }.map { it.orderDate }.toSet() + today

        // 읽기 요청이므로 토큰이 거부되면 새로 받아 한 번만 다시 부른다.
        val (state, rows) = try {
            fetch(account, dates)
        } catch (e: KiwoomReadException) {
            if (!e.authFailed) throw e
            tokens.forget(accountId)
            fetch(account, dates)
        }
        transaction.executeWithoutResult { save(accountId, state, rows) }
        return state
    }

    private fun fetch(account: MemberAccount, dates: Set<LocalDate>): Pair<BrokerState, Map<LocalDate, List<KiwoomOrderRow>>> {
        val session = session(account)
        val rows = dates.associateWith { kiwoom.orders(session, it) }
        // 주문을 먼저 읽고 잔고를 나중에 읽는다. 그 사이 체결된 것은 잔고에 이미 들어가 매도 수량이 부풀지 않는다.
        return BrokerState(kiwoom.deposit(session), kiwoom.balance(session)) to rows
    }

    private fun save(accountId: Long, state: BrokerState, rowsByDate: Map<LocalDate, List<KiwoomOrderRow>>) {
        settings.lock(accountId)
        val now = LocalDateTime.now(clock)
        val total = state.balance
        balances.save(
            BrokerBalance(
                accountId, state.deposit.deposit, state.deposit.orderable, total.purchaseAmount, total.evalAmount,
                total.profit, total.profitRate, total.totalAsset, syncedAt = now,
            )
        )
        val oldHoldings = holdings.findAllByAccountId(accountId).associateBy { it.stockCode }
        val codes = total.holdings.map { it.stockCode }.toSet()
        holdings.deleteAll(oldHoldings.values.filter { it.stockCode !in codes })
        total.holdings.forEach { item ->
            val row = oldHoldings[item.stockCode]
                ?: BrokerHolding(null, accountId, item.stockCode, item.stockName, 0, 0, item.currentPrice, 0, 0, 0)
            row.stockName = item.stockName
            row.qty = item.qty
            row.availableQty = item.availableQty
            row.currentPrice = item.currentPrice
            row.purchaseAmount = item.purchaseAmount
            row.evalAmount = item.evalAmount
            row.profit = item.profit
            holdings.save(row)
        }
        val ours = tradeOrders.findAllByAccountIdAndOrderDateIn(accountId, rowsByDate.keys).groupBy { it.orderDate }
        rowsByDate.forEach { (date, rows) ->
            saveBrokerOrders(accountId, date, rows)
            tradeOrders.saveAll(OrderReconciler.reconcile(ours[date].orEmpty(), rows, now))
        }
    }

    private fun saveBrokerOrders(accountId: Long, date: LocalDate, rows: List<KiwoomOrderRow>) {
        val old = brokerOrders.findAllByAccountIdAndOrderDate(accountId, date).associateBy { it.orderNo }
        rows.distinctBy { it.orderNo }.forEach { item ->
            val row = old[item.orderNo] ?: BrokerOrder(
                null, accountId, date, item.orderNo, item.originalNo, item.stockCode, item.stockName, item.side, item.kind, item.time,
                item.qty, item.price, item.filledQty, item.filledPrice, item.remainingQty,
            )
            row.kind = item.kind.take(60)
            row.qty = item.qty
            row.price = item.price
            row.filledQty = item.filledQty
            row.filledPrice = item.filledPrice
            row.remainingQty = item.remainingQty
            brokerOrders.save(row)
        }
    }
}
