package com.ats.server.domain.trade.service

import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.rule.Position
import java.time.DayOfWeek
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
    private val ledgers: LedgerService,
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

    /** 이 앱 키에 실제로 연결된 계좌번호 */
    fun accountNumber(account: MemberAccount): String = withFreshToken(account.memberAccountId!!) { kiwoom.accountNumber(session(account)) }

    /** 읽기 요청이므로 토큰이 거부되면 새로 받아 한 번만 다시 부른다. */
    private fun <T> withFreshToken(accountId: Long, read: () -> T): T = try {
        read()
    } catch (e: KiwoomReadException) {
        if (!e.authFailed) throw e
        tokens.forget(accountId)
        read()
    }

    private fun fetchAndSave(account: MemberAccount): BrokerState {
        val accountId = account.memberAccountId!!
        val today = LocalDate.now(clock)
        // 지난 날에 끝나지 않은 주문도 그날 내역으로 마무리한다.
        val dates = tradeOrders.findAllByAccountIdAndStatusIn(accountId, OrderStatus.entries.filter { it.open })
            .filter { it.mode.sendsOrders }.map { it.orderDate }.toMutableSet().apply { add(today) }

        // 자동매매가 산 주식이 있으면, 동기화하지 못한 날에 직접 판 것이 있는지 그 날들의 내역도 본다.
        val mode = if (account.isVirtual == "Y") TradeMode.MOCK else TradeMode.LIVE
        val missedFrom = if (ledgers.load(accountId, mode, today).positions.isEmpty()) today
        else balances.findById(accountId).orElse(null)?.syncedAt?.toLocalDate() ?: LocalDate.MIN
        val oldest = today.minusDays(MAX_MISSED_DAYS)
        dates += generateSequence(maxOf(missedFrom, oldest)) { it.plusDays(1) }.takeWhile { it < today }.filter { it.dayOfWeek < DayOfWeek.SATURDAY }

        fun read(lastTry: Boolean): Pair<BrokerState, Boolean> {
            val (state, rows) = withFreshToken(accountId) { fetch(account, dates) }
            return state to transaction.execute { save(accountId, mode, state, rows, missedFrom < oldest, lastTry) }!!
        }
        val (state, matched) = read(lastTry = false)
        // 주문내역과 잔고를 읽는 사이에 체결되면 어긋나 보일 수 있으므로, 한 번 더 읽어도 다를 때만 멈춘다.
        return if (matched) state else read(lastTry = true).first
    }

    private fun fetch(account: MemberAccount, dates: Set<LocalDate>): Pair<BrokerState, Map<LocalDate, List<KiwoomOrderRow>>> {
        val session = session(account)
        val rows = dates.associateWith { kiwoom.orders(session, it) }
        // 주문을 먼저 읽고 잔고를 나중에 읽는다. 그 사이 체결된 것은 잔고에 이미 들어가 매도 수량이 부풀지 않는다.
        return BrokerState(kiwoom.deposit(session), kiwoom.balance(session)) to rows
    }

    /** 자동매매 장부가 잔고와 맞으면 true */
    private fun save(
        accountId: Long, mode: TradeMode, state: BrokerState, rowsByDate: Map<LocalDate, List<KiwoomOrderRow>>, unseenDays: Boolean, stopMismatch: Boolean,
    ): Boolean {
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
        tradeOrders.flush()
        brokerOrders.flush()
        val mismatches = mismatches(accountId, mode, total, rowsByDate, unseenDays, now)
        if (stopMismatch) mismatches.forEach { (position, reason) -> ledgers.stop(accountId, mode, position.stockCode, position.stockName, reason) }
        return mismatches.isEmpty()
    }

    /** 자동매매가 샀다고 적힌 수량을 더는 믿을 수 없는 종목과 이유. 이미 멈춘 종목은 뺀다. */
    private fun mismatches(
        accountId: Long, mode: TradeMode, balance: KiwoomBalance, rowsByDate: Map<LocalDate, List<KiwoomOrderRow>>, unseenDays: Boolean, now: LocalDateTime,
    ): List<Pair<Position, String>> {
        val ledger = ledgers.load(accountId, mode, now.toLocalDate())
        val positions = ledger.positions.values.filter { it.stockCode !in ledger.stops }
        if (positions.isEmpty()) return emptyList()
        val held = balance.holdings.associate { it.stockCode to it.qty }
        val orders = tradeOrders.findAllByAccountIdAndModeOrderByIdAsc(accountId, mode).groupBy { it.stockCode }
        return positions.mapNotNull { position ->
            val qty = held[position.stockCode] ?: 0
            val ours = orders.getValue(position.stockCode)
            val vanished = ours.any { order ->
                order.filledQty > 0 && order.brokerOrderNo != null && rowsByDate[order.orderDate]?.none { it.orderNo == order.brokerOrderNo } == true
            }
            // 방금 체결된 주문은 잔고에 늦게 나타날 수 있다. 그동안에도 실제 매도가능수량보다 많이 팔지는 않는다.
            val settling = ours.any { it.status.open || it.updatedAt > now.minusMinutes(SETTLE_MINUTES) }
            when {
                unseenDays -> "${MAX_MISSED_DAYS}일 넘게 키움과 동기화하지 못해, 그 사이 직접 판 것이 있는지 확인할 수 없습니다."
                vanished -> "자동매매가 낸 주문이 키움 주문내역에서 사라졌습니다. 모의투자를 초기화했거나 다른 계좌일 수 있습니다."
                qty < position.qty && !settling -> "자동매매가 산 수량은 ${position.qty}주인데 키움 잔고는 ${qty}주입니다. 모의투자 초기화, 출고, 액면병합 등을 확인하세요."
                else -> null
            }?.let { position to it }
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

    companion object {
        private const val MAX_MISSED_DAYS = 31L
        private const val SETTLE_MINUTES = 2L
    }
}
