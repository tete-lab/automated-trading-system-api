package com.ats.server.domain.trade.service

import com.ats.server.domain.trade.entity.Side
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
import com.ats.server.domain.trade.rule.OrderReconciler
import com.ats.server.infra.kiwoom.client.KiwoomBalance
import com.ats.server.infra.kiwoom.client.KiwoomDeposit
import com.ats.server.infra.kiwoom.client.KiwoomOrderRow
import com.ats.server.infra.kiwoom.client.KiwoomReadException
import com.ats.server.infra.kiwoom.client.KiwoomSession
import com.ats.server.infra.kiwoom.client.KiwoomTradeClient
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.math.BigDecimal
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
    private val ledgers: LedgerService,
    private val clock: Clock,
    private val lock: TradeLock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 실패하면 이유를 저장하고 null을 돌려준다. 마지막으로 성공한 잔고는 지우지 않는다. */
    fun sync(accountId: Long): BrokerState? {
        val account = accounts.findById(accountId).orElse(null) ?: return null
        return try {
            fetchAndSave(account)
        } catch (e: Exception) {
            log.warn("키움 동기화 실패 (계좌 $accountId): ${e.javaClass.simpleName} ${e.message?.take(200)}")
            val message = if (e is KiwoomReadException || e is IllegalStateException || e is IllegalArgumentException) e.message!! else "키움에 연결하지 못했습니다. (${e.javaClass.simpleName})"
            lock.run(accountId) {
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
        // 끝나지 않은 주문도 그 사이 체결되어 사용자가 직접 팔았을 수 있다.
        val mode = if (account.isVirtual == "Y") TradeMode.MOCK else TradeMode.LIVE
        val ledger = ledgers.load(accountId, mode, today)
        val missedFrom = if (ledger.positions.isEmpty() && ledger.open.isEmpty()) today
        else balances.findById(accountId).orElse(null)?.syncedAt?.toLocalDate() ?: LocalDate.MIN
        val oldest = today.minusDays(MAX_MISSED_DAYS)
        dates += generateSequence(maxOf(missedFrom, oldest)) { it.plusDays(1) }.takeWhile { it < today }.filter { it.dayOfWeek < DayOfWeek.SATURDAY }

        fun read(lastTry: Boolean): Pair<BrokerState, Boolean> {
            val (state, rows) = withFreshToken(accountId) { fetch(account, dates) }
            return state to lock.run(accountId) { save(accountId, mode, state, rows, missedFrom < oldest, lastTry) }
        }
        val (state, done) = read(lastTry = false)
        // 주문내역과 잔고를 읽는 사이에 체결되면 어긋나 보일 수 있으므로, 한 번 더 읽어도 다를 때만 멈춘다.
        return if (done) state else read(lastTry = true).first
    }

    private fun fetch(account: MemberAccount, dates: Set<LocalDate>): Pair<BrokerState, Map<LocalDate, List<KiwoomOrderRow>>> {
        val session = session(account)
        val rows = dates.associateWith { kiwoom.orders(session, it) }
        // 주문을 먼저 읽고 잔고를 나중에 읽는다. 그 사이 체결된 것은 잔고에 이미 들어가 매도 수량이 부풀지 않는다.
        return BrokerState(kiwoom.deposit(session), kiwoom.balance(session)) to rows
    }

    /** 자동매매 장부와 잔고 확인이 끝났으면 true. 어긋난 것이 있어 한 번 더 읽어야 하면 false */
    private fun save(
        accountId: Long, mode: TradeMode, state: BrokerState, rowsByDate: Map<LocalDate, List<KiwoomOrderRow>>, unseenDays: Boolean, stopMismatch: Boolean,
    ): Boolean {
        val now = LocalDateTime.now(clock)
        val total = state.balance
        val balance = balances.save(
            BrokerBalance(
                accountId, state.deposit.deposit, state.deposit.orderable, total.purchaseAmount, total.evalAmount,
                total.profit, total.profitRate, total.totalAsset, syncedAt = balances.findById(accountId).orElse(null)?.syncedAt,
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
        // 어긋난 것을 한 번 더 확인해야 하면 시각을 그대로 둔다. 두 번째 읽기가 실패해도 다음 동기화가 못 본 날부터 다시 확인한다.
        val done = mismatches.isEmpty() || stopMismatch
        if (done) balance.syncedAt = now
        return done
    }

    /** 자동매매가 샀다고 적힌 수량을 더는 믿을 수 없는 종목과 이유. 이미 멈춘 종목은 뺀다. */
    private fun mismatches(
        accountId: Long, mode: TradeMode, balance: KiwoomBalance, rowsByDate: Map<LocalDate, List<KiwoomOrderRow>>, unseenDays: Boolean, now: LocalDateTime,
    ): List<Pair<Position, String>> {
        val ledger = ledgers.load(accountId, mode, now.toLocalDate())
        val positions = ledger.positions.values.filter { it.stockCode !in ledger.stops }
        // 못 본 날이 있는데 결과를 모르는 매수는, 나중에 체결로 밝혀져도 그 사이 직접 판 것을 알 수 없으므로 지금 멈춘다.
        val unknownBuys = if (!unseenDays) emptyList() else ledger.open
            .filter { it.side == Side.BUY && it.orderDate < now.toLocalDate() && it.stockCode !in ledger.positions && it.stockCode !in ledger.stops }
            .distinctBy { it.stockCode }.map { Position(it.stockCode, it.stockName, 0, BigDecimal.ZERO) to UNSEEN }
        if (positions.isEmpty()) return unknownBuys
        val held = balance.holdings.associate { it.stockCode to it.qty }
        val orders = tradeOrders.findAllByAccountIdAndModeOrderByIdAsc(accountId, mode).groupBy { it.stockCode }
        return unknownBuys + positions.mapNotNull { position ->
            val qty = held[position.stockCode] ?: 0
            val ours = orders.getValue(position.stockCode)
            val vanished = ours.any { order ->
                order.filledQty > 0 && order.brokerOrderNo != null && rowsByDate[order.orderDate]?.none { it.orderNo == order.brokerOrderNo } == true
            }
            // 방금 체결된 주문은 잔고에 늦게 나타날 수 있다. 그동안에도 실제 매도가능수량보다 많이 팔지는 않는다.
            val settling = ours.any { it.status.open || it.updatedAt > now.minusMinutes(SETTLE_MINUTES) }
            when {
                unseenDays -> UNSEEN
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
        private const val UNSEEN = "${MAX_MISSED_DAYS}일 넘게 키움과 동기화하지 못해, 그 사이 직접 판 것이 있는지 확인할 수 없습니다."
        private const val SETTLE_MINUTES = 2L
    }
}
