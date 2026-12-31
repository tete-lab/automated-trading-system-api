package com.ats.server.domain.trade.service

import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.token.service.AccountTokenService
import com.ats.server.domain.trade.entity.Decision
import com.ats.server.domain.trade.entity.MarketDay
import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.SellScope
import com.ats.server.domain.trade.entity.Side
import com.ats.server.domain.trade.entity.SignalStatus
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.entity.TradeOrder
import com.ats.server.domain.trade.entity.TradeSignal
import com.ats.server.domain.trade.repository.BrokerHoldingRepository
import com.ats.server.domain.trade.repository.TradeOrderRepository
import com.ats.server.domain.trade.repository.TradeSettingRepository
import com.ats.server.domain.trade.repository.TradeSignalRepository
import com.ats.server.domain.trade.rule.AccountState
import com.ats.server.domain.trade.rule.GuardResult
import com.ats.server.domain.trade.rule.Ledger
import com.ats.server.domain.trade.rule.OrderContext
import com.ats.server.domain.trade.rule.OrderGuard
import com.ats.server.domain.trade.rule.Quote
import com.ats.server.infra.kiwoom.client.KiwoomTradeClient
import com.ats.server.infra.kiwoom.client.SendResult
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime

fun MemberAccount.tradeState() = AccountState(
    active = isActive == "Y", virtual = isVirtual == "Y", hasKeys = !apiKey.isNullOrBlank() && !secretKey.isNullOrBlank(),
)

/**
 * 대기 중인 신호로 주문을 낸다.
 *
 * 순서: 설정 행 잠금 → 모든 검사 → 주문을 SENDING으로 저장(유일 키) → 커밋 → 한 번 전송 → 결과 저장.
 * 저장이 먼저라서 서버가 언제 꺼지더라도 같은 신호로 두 번 보내지 않는다. 결과를 모르면 UNKNOWN으로 두고 조회로만 맞춘다.
 */
@Service
class TradeExecutor(
    private val accounts: MemberAccountRepository,
    private val settings: TradeSettingRepository,
    private val signals: TradeSignalRepository,
    private val orders: TradeOrderRepository,
    private val holdings: BrokerHoldingRepository,
    private val market: KisMarketService,
    private val broker: BrokerSyncService,
    private val kiwoom: KiwoomTradeClient,
    private val tokens: AccountTokenService,
    private val logs: TradeLogService,
    private val clock: Clock,
    @Value("\${ats.autotrade.live-enabled:false}") private val liveEnabled: Boolean,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /** 한 계좌를 한 번 처리한다. 장중에 1분마다 불린다. */
    fun run(accountId: Long) {
        val account = accounts.findById(accountId).orElse(null) ?: return
        val setting = settings.findById(accountId).orElse(null) ?: return
        val state = account.tradeState()
        val synced = if (state.active && state.hasKeys) broker.sync(accountId) else null
        if (setting.stopped || setting.mode == TradeMode.OFF || !state.active) return

        val today = LocalDate.now(clock)
        val waiting = signals.findAllByAccountIdAndStatus(accountId, SignalStatus.WAITING).filter { isForToday(it, today) }
        if (waiting.isEmpty()) return

        val quotes = HashMap<String, Quote?>()
        var orderable = synced?.deposit?.orderable
        // 파는 것을 먼저 처리한다.
        for (signal in waiting.sortedWith(compareByDescending<TradeSignal> { it.decision }.thenBy { it.rankNo ?: Int.MAX_VALUE })) {
            try {
                val placed = place(account, signal, quotes, orderable, synced)
                if (placed != null && placed.side == Side.BUY) {
                    orderable = orderable?.minus((placed.price * placed.qty.toBigDecimal() * FEE_MARGIN).setScale(0, RoundingMode.UP).toLong())
                }
            } catch (e: Exception) {
                // 한 종목의 문제로 나머지 매도까지 멈추지 않는다.
                log.error("자동매매 처리 실패 (계좌 $accountId, ${signal.stockCode})", e)
                logs.signal(signal, setting.mode, signal.side(), "ERROR", "처리 중 오류가 나서 주문하지 않았거나 결과를 저장하지 못했습니다. (${e.javaClass.simpleName})")
            }
        }
    }

    /** 신호는 기준일 바로 다음 개장일에만 쓴다. 지났으면 끝내고, 확인할 수 없으면 주문하지 않는다. */
    private fun isForToday(signal: TradeSignal, today: LocalDate): Boolean {
        val tradeDay = market.nextOpenDay(signal.baseDate)
        return when {
            tradeDay == null -> {
                updateSignal(signal, SignalStatus.WAITING, "개장일을 확인하지 못해 주문하지 않았습니다.")
                false
            }
            tradeDay < today -> {
                updateSignal(signal, SignalStatus.EXPIRED, signal.statusReason ?: "주문할 수 있는 날이 지났습니다.")
                false
            }
            else -> tradeDay == today
        }
    }

    private fun place(account: MemberAccount, signal: TradeSignal, quotes: MutableMap<String, Quote?>, orderable: Long?, synced: BrokerState?): TradeOrder? {
        val side = signal.side()
        val today = LocalDate.now(clock)
        val before = settings.findById(signal.accountId).orElseThrow()
        val ledgerBefore = ledger(signal.accountId, before.mode, today)
        if (side == Side.SELL && before.sellScope == SellScope.AUTO_ONLY && signal.stockCode !in ledgerBefore.positions) {
            return deny(signal, before.mode, side, GuardResult.Denied("NOTHING_TO_SELL", "자동매매가 산 수량이 없습니다."))
        }
        // 느린 조회는 잠그기 전에 끝낸다. 손실 계산용 시세는 이번 실행에서 한 번씩만 받는다.
        if (side == Side.BUY) ledgerBefore.positions.keys.forEach { code -> quotes.getOrPut(code) { market.quote(code) } }
        val quote = market.quote(signal.stockCode)
        quotes[signal.stockCode] = quote
        val marketDay = market.day(today)
        val previousDay = market.previousOpenDay(today)

        val (order, denied) = try {
            transaction.execute {
                reserve(signal, side, quote, quotes, orderable, synced, marketDay, previousDay)
            }!!
        } catch (e: DataIntegrityViolationException) {
            null to GuardResult.Denied("DUPLICATE", "같은 신호로 이미 주문했습니다.")
        }
        if (order == null) return deny(signal, before.mode, side, denied!!)
        if (!order.mode.sendsOrders) {
            logs.signal(signal, order.mode, side, "SIMULATED", "모의 실행: ${order.describe()} 주문을 기록만 했습니다.")
            return order
        }
        send(account.memberAccountId!!, order, signal)
        return order
    }

    /** 잠근 상태에서 검사하고 주문을 먼저 저장한다. */
    private fun reserve(
        signalBefore: TradeSignal, side: Side, quote: Quote?, quotes: Map<String, Quote?>, orderable: Long?, synced: BrokerState?,
        marketDay: MarketDay?, previousDay: LocalDate?,
    ): Pair<TradeOrder?, GuardResult.Denied?> {
        val setting = settings.lock(signalBefore.accountId)!!
        val account = accounts.findById(signalBefore.accountId).orElseThrow()
        val signal = signals.findById(signalBefore.id!!).orElse(null)
        val now = LocalDateTime.now(clock)
        if (signal == null || signal.status != SignalStatus.WAITING || signal.decision != signalBefore.decision) {
            return null to GuardResult.Denied("SIGNAL_CHANGED", "그 사이 신호가 처리되었거나 바뀌었습니다.")
        }
        val ledger = ledger(signal.accountId, setting.mode, now.toLocalDate())
        val brokerAvailable = if (setting.mode.sendsOrders) {
            synced?.balance?.let { balance -> balance.holdings.firstOrNull { it.stockCode == signal.stockCode }?.availableQty ?: 0 }
        } else holdings.findAllByAccountId(signal.accountId).firstOrNull { it.stockCode == signal.stockCode }?.availableQty

        val result = OrderGuard.check(
            OrderContext(
                now = now, setting = setting, account = account.tradeState(), liveEnabledOnServer = liveEnabled,
                marketDay = marketDay, firstTradingDayOfYear = previousDay == null || previousDay.year < now.year,
                side = side, stockCode = signal.stockCode, quote = quote, ledger = ledger, dayProfit = dayProfit(ledger, quotes),
                orderable = orderable, brokerAvailable = brokerAvailable,
            )
        )
        if (result is GuardResult.Denied) {
            if (result.code == "LOSS_LIMIT") setting.lossHaltDate = now.toLocalDate() // 가격이 다시 올라도 오늘은 사지 않는다
            return null to result
        }
        result as GuardResult.Allowed
        val simulated = !setting.mode.sendsOrders
        val order = orders.saveAndFlush(
            TradeOrder(
                accountId = signal.accountId, mode = setting.mode, signalId = signal.id!!,
                idempotencyKey = idempotencyKey(account, signal, side),
                stockCode = signal.stockCode, stockName = signal.stockName, side = side, orderType = result.type,
                qty = result.qty, price = result.price, reason = signal.reason,
                status = if (simulated) OrderStatus.FILLED else OrderStatus.SENDING,
                message = if (simulated) "모의 실행: 현재가에 전부 체결된 것으로 기록" else null,
                orderDate = now.toLocalDate(), requestedAt = now, updatedAt = now,
                filledQty = if (simulated) result.qty else 0, filledPrice = if (simulated) result.price else BigDecimal.ZERO,
            )
        )
        signal.status = SignalStatus.ORDERED
        signal.statusReason = null
        signal.updatedAt = now
        return order to null
    }

    private fun send(accountId: Long, order: TradeOrder, signal: TradeSignal) {
        // 토큰 발급처럼 느린 준비를 먼저 끝내고, 보내기 직전에 정지와 모드를 다시 확인한다.
        val result = try {
            val account = accounts.findById(accountId).orElseThrow()
            val session = broker.session(account)
            val setting = settings.findById(accountId).orElseThrow()
            val problem = if (setting.mode != order.mode) "거래 모드가 바뀌었습니다." else OrderGuard.modeProblem(setting, account.tradeState(), liveEnabled)?.message
            if (problem != null) SendResult.NotSent(problem)
            else kiwoom.order(session, order.side, order.stockCode, order.qty, order.price, order.orderType)
        } catch (e: Exception) {
            // order()는 전송 중 오류를 결과로 돌려준다. 여기로 오는 것은 토큰 발급 실패처럼 보내기 전 오류다.
            SendResult.NotSent("키움 접속 준비에 실패했습니다. (${e.javaClass.simpleName})")
        }
        val (status, message) = when (result) {
            is SendResult.Accepted -> OrderStatus.ACCEPTED to "키움 접수 (주문번호 ${result.orderNo})"
            is SendResult.Rejected -> OrderStatus.REJECTED to result.message
            is SendResult.NotSent -> OrderStatus.NOT_SENT to result.message
            is SendResult.Unknown -> OrderStatus.UNKNOWN to "${result.message} 다시 보내지 않고 주문내역으로 확인합니다."
        }
        transaction.executeWithoutResult {
            settings.lock(accountId)
            val saved = orders.findById(order.id!!).orElseThrow()
            // 그 사이 다른 실행이 조회로 이미 맞췄으면 덮어쓰지 않는다.
            if (saved.brokerOrderNo == null) {
                saved.status = status
                saved.message = message.take(500)
                saved.brokerOrderNo = (result as? SendResult.Accepted)?.orderNo
                saved.updatedAt = LocalDateTime.now(clock)
            }
        }
        logs.signal(signal, order.mode, order.side, status.name, "${order.describe()}: $message")
        if (result is SendResult.Rejected && result.authFailed) tokens.forget(accountId)
    }

    private fun deny(signal: TradeSignal, mode: TradeMode, side: Side, denied: GuardResult.Denied): TradeOrder? {
        updateSignal(signal, SignalStatus.WAITING, denied.message)
        logs.signal(signal, mode, side, denied.code, denied.message)
        return null
    }

    private fun updateSignal(signal: TradeSignal, status: SignalStatus, reason: String) = transaction.executeWithoutResult {
        settings.lock(signal.accountId)
        val saved = signals.findById(signal.id!!).orElse(null)
        if (saved != null && saved.status == SignalStatus.WAITING) {
            saved.status = status
            saved.statusReason = reason.take(500)
            saved.updatedAt = LocalDateTime.now(clock)
        }
    }

    private fun ledger(accountId: Long, mode: TradeMode, today: LocalDate) = Ledger(orders.findAllByAccountIdAndModeOrderByIdAsc(accountId, mode), today)

    /** 오늘 실현손익(매입가 기준) + 보유분의 오늘 평가 변동(전일 종가 기준, 오늘 산 것은 매입가 기준) */
    private fun dayProfit(ledger: Ledger, quotes: Map<String, Quote?>): BigDecimal? {
        var total = ledger.realizedToday
        for (position in ledger.positions.values) {
            val quote = quotes[position.stockCode] ?: return null
            val older = (position.qty - position.boughtTodayQty).toBigDecimal()
            total += quote.price * position.qty.toBigDecimal() - quote.basePrice * older - position.boughtTodayCost
        }
        return total.setScale(0, RoundingMode.HALF_UP)
    }

    /** 같은 키움 계좌를 두 번 등록해도 한 신호는 한 번만 주문되도록 계좌번호로 만든다. */
    private fun idempotencyKey(account: MemberAccount, signal: TradeSignal, side: Side): String {
        val number = account.accountNum.filter { it.isLetterOrDigit() }
        return "${account.member.memberId}:$number:${account.isVirtual}:${signal.baseDate}:${signal.stockCode}:$side"
    }

    private fun TradeSignal.side() = if (decision == Decision.BUY) Side.BUY else Side.SELL

    private fun TradeOrder.describe() = "$stockName ${qty}주 ${if (side == Side.BUY) "매수" else "매도"} (${price.setScale(0, RoundingMode.HALF_UP).toPlainString()}원)"

    companion object {
        private val FEE_MARGIN = BigDecimal("1.005")
    }
}
