package com.ats.server.domain.trade.rule

import com.ats.server.domain.trade.entity.MarketDay
import com.ats.server.domain.trade.entity.OrderType
import com.ats.server.domain.trade.entity.SellScope
import com.ats.server.domain.trade.entity.Side
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.entity.TradeSetting
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime

/** 주문 직전에 한투에서 가져온 현재가 */
data class Quote(
    val price: BigDecimal,
    /** 전일 종가. 하루 손익 계산의 기준 */
    val basePrice: BigDecimal,
    val at: LocalDateTime,
    val tradedToday: Boolean,
    val halted: Boolean,
    /** 관리종목, 정리매매, 투자경고, 투자위험, 투자주의환기 */
    val buyBlockedReason: String?,
)

/** 모드를 켤 수 있는지, 지금 주문을 보내도 되는지 판단할 때 쓰는 계좌 상태 */
data class AccountState(val active: Boolean, val virtual: Boolean, val hasKeys: Boolean)

data class OrderContext(
    val now: LocalDateTime,
    val setting: TradeSetting,
    val account: AccountState,
    val liveEnabledOnServer: Boolean,
    val marketDay: MarketDay?,
    val firstTradingDayOfYear: Boolean,
    val side: Side,
    val stockCode: String,
    val quote: Quote?,
    val ledger: Ledger,
    /** 자동매매분의 오늘 손익. 시세를 못 구해 계산할 수 없으면 null */
    val dayProfit: BigDecimal?,
    /** 쓸 수 있는 돈. 모의 실행이면 남은 가상 현금, 아니면 키움 주문가능금액 */
    val orderable: Long?,
    /** 키움 매매가능수량. 확인하지 못했으면 null */
    val brokerAvailable: Long?,
)

sealed interface GuardResult {
    data class Allowed(val qty: Long, val price: BigDecimal, val type: OrderType) : GuardResult
    data class Denied(val code: String, val message: String) : GuardResult
}

/** 주문 하나를 내기 전의 모든 검사. 하나라도 확인할 수 없으면 주문하지 않는다. */
object OrderGuard {
    private val DEFAULT_OPEN: LocalTime = LocalTime.of(9, 0)
    private val DEFAULT_CLOSE: LocalTime = LocalTime.of(15, 30)
    private val NEW_YEAR_OPEN: LocalTime = LocalTime.of(10, 0)
    private const val AFTER_OPEN_MINUTES = 5L    // 시가가 정해지고 시세가 안정될 시간
    private const val BEFORE_CLOSE_MINUTES = 15L // 15:20부터 종가 동시호가
    private val FEE_MARGIN = BigDecimal("1.005")

    fun check(context: OrderContext): GuardResult =
        modeProblem(context.setting, context.account, context.liveEnabledOnServer)
            ?: marketProblem(context)
            ?: quoteProblem(context)
            ?: commonLimitProblem(context)
            ?: if (context.side == Side.BUY) buy(context) else sell(context)

    /** 보내기 직전에도 한 번 더 부른다. */
    fun modeProblem(setting: TradeSetting, account: AccountState, liveEnabledOnServer: Boolean): GuardResult.Denied? = when {
        setting.stopped -> denied("STOPPED", "즉시 정지 상태입니다.")
        setting.mode == TradeMode.OFF -> denied("MODE_OFF", "자동매매가 꺼져 있습니다.")
        !account.active -> denied("ACCOUNT_INACTIVE", "비활성 계좌입니다.")
        !setting.mode.sendsOrders -> null
        !account.hasKeys -> denied("NO_KEYS", "키움 API 키가 없습니다.")
        setting.mode == TradeMode.MOCK && !account.virtual -> denied("ACCOUNT_MISMATCH", "모의투자 계좌가 아닙니다.")
        setting.mode == TradeMode.LIVE && account.virtual -> denied("ACCOUNT_MISMATCH", "실거래 계좌가 아닙니다.")
        setting.mode == TradeMode.LIVE && !liveEnabledOnServer -> denied("LIVE_DISABLED", "서버에서 실거래가 허용되지 않았습니다. (ATS_LIVE_TRADING_ENABLED)")
        setting.mode == TradeMode.LIVE && setting.liveConfirmedAt == null -> denied("LIVE_NOT_CONFIRMED", "화면에서 실거래를 확인하지 않았습니다.")
        else -> null
    }

    /** 주문을 낼 수 있는 시간. 휴장일이면 null */
    fun orderWindow(day: MarketDay, firstTradingDayOfYear: Boolean): Pair<LocalTime, LocalTime>? {
        if (!day.open) return null
        val open = day.openTime ?: if (firstTradingDayOfYear) NEW_YEAR_OPEN else DEFAULT_OPEN
        val close = day.closeTime ?: DEFAULT_CLOSE
        return open.plusMinutes(AFTER_OPEN_MINUTES) to close.minusMinutes(BEFORE_CLOSE_MINUTES)
    }

    private fun marketProblem(c: OrderContext): GuardResult.Denied? {
        val day = c.marketDay?.takeIf { it.date == c.now.toLocalDate() }
            ?: return denied("CALENDAR_UNKNOWN", "오늘이 개장일인지 확인하지 못했습니다.")
        val (from, until) = orderWindow(day, c.firstTradingDayOfYear) ?: return denied("HOLIDAY", "휴장일입니다.")
        val time = c.now.toLocalTime()
        return if (time < from || time >= until) denied("MARKET_CLOSED", "주문 시간($from~$until)이 아닙니다.") else null
    }

    private fun quoteProblem(c: OrderContext): GuardResult.Denied? {
        val quote = c.quote ?: return denied("NO_QUOTE", "한투 현재가를 가져오지 못했습니다.")
        val age = Duration.between(quote.at, c.now).seconds
        return when {
            quote.price.signum() <= 0 -> denied("NO_QUOTE", "현재가가 올바르지 않습니다.")
            // 시각만 오는 시세라, 전날 오후 시각이면 미래로 보인다.
            age > c.setting.maxQuoteAgeSec || age < -CLOCK_SKEW_SECONDS ->
                denied("STALE_QUOTE", "시세가 오래되었습니다. (시세 시각 ${quote.at.toLocalTime()}, 허용 ${c.setting.maxQuoteAgeSec}초)")
            quote.halted -> denied("HALTED", "거래가 정지된 종목입니다.")
            !quote.tradedToday -> denied("NOT_TRADED_YET", "오늘 아직 체결이 없습니다.")
            else -> null
        }
    }

    private fun commonLimitProblem(c: OrderContext): GuardResult.Denied? {
        val pending = c.ledger.open.firstOrNull { it.stockCode == c.stockCode }
        return when {
            pending != null -> denied("ORDER_IN_PROGRESS", "이 종목에 끝나지 않은 주문이 있습니다. (주문 ${pending.id})")
            c.stockCode in c.ledger.stops -> denied("POSITION_STOPPED", "이 종목은 자동매매를 멈췄습니다. ${c.ledger.stops.getValue(c.stockCode).reason}")
            else -> null
        }
    }

    private fun buy(c: OrderContext): GuardResult {
        val setting = c.setting
        val price = c.quote!!.price
        // 한도 때문에 손실을 줄이는 매도까지 막히지 않게 매수에만 적용한다.
        if (c.ledger.ordersToday >= setting.dailyOrderCount) return denied("DAILY_COUNT", "하루 주문 수 한도(${setting.dailyOrderCount}건)에 도달해 새로 사지 않습니다.")
        c.quote.buyBlockedReason?.let { return denied("RISKY_STOCK", "$it 종목은 사지 않습니다.") }
        if (setting.lossHaltDate == c.now.toLocalDate()) return denied("LOSS_LIMIT", "하루 손실 한도에 걸려 오늘은 새로 사지 않습니다.")
        val profit = c.dayProfit ?: return denied("LOSS_UNKNOWN", "보유 종목 시세를 다 가져오지 못해 하루 손실을 계산할 수 없습니다.")
        if (profit <= setting.dailyLossLimit.toBigDecimal().negate()) {
            return denied("LOSS_LIMIT", "하루 손실 한도(${setting.dailyLossLimit}원)에 도달했습니다. (오늘 손익 ${profit.toPlainString()}원)")
        }
        if (c.stockCode !in c.ledger.activeStocks && c.ledger.activeStocks.size >= setting.maxPositions) {
            return denied("MAX_POSITIONS", "최대 보유 종목 수(${setting.maxPositions})에 도달했습니다.")
        }
        val orderable = c.orderable ?: return denied("BALANCE_UNKNOWN", "키움 주문가능금액을 확인하지 못했습니다.")

        val budgets = listOf(
            "1회 한도" to setting.perOrderAmount.toBigDecimal(),
            "하루 매수 한도의 남은 금액" to setting.dailyBuyAmount.toBigDecimal() - c.ledger.boughtToday,
            "종목당 한도의 남은 금액" to setting.perStockAmount.toBigDecimal() - c.ledger.invested(c.stockCode),
            (if (setting.mode.sendsOrders) "수수료를 뺀 주문가능금액" else "남은 가상 현금") to orderable.toBigDecimal().divide(FEE_MARGIN, 0, RoundingMode.DOWN),
        )
        val (name, budget) = budgets.minBy { it.second }
        val qty = budget.divide(price, 0, RoundingMode.DOWN).toLong()
        if (qty < 1) return denied("LIMIT_AMOUNT", "$name(${budget.max(BigDecimal.ZERO).toPlainString()}원)이 1주 가격(${price.toPlainString()}원)보다 작습니다.")
        return GuardResult.Allowed(qty, price, OrderType.LIMIT)
    }

    private fun sell(c: OrderContext): GuardResult {
        val auto = c.ledger.positions[c.stockCode]?.qty ?: 0
        val sellable = when {
            c.setting.mode.sendsOrders -> {
                val available = c.brokerAvailable ?: return denied("HOLDING_UNKNOWN", "키움 보유 수량을 확인하지 못했습니다.")
                if (sellsOnlyAuto(c.setting, c.ledger, c.stockCode)) minOf(auto, available) else available
            }
            sellsOnlyAuto(c.setting, c.ledger, c.stockCode) -> auto
            // 모의 실행에서는 실제 보유가 줄지 않으므로 이미 판 것으로 기록한 수량을 뺀다.
            else -> (c.brokerAvailable ?: 0) + auto - c.ledger.soldBeyondPosition(c.stockCode)
        }
        if (sellable < 1) return nothingToSell(c.setting, c.ledger, c.stockCode)
        return GuardResult.Allowed(sellable, c.quote!!.price, c.setting.sellOrderType)
    }

    /** 자동매매가 산 수량만 팔 종목인지. 제외한 종목은 매도 대상이 전체 보유여도 직접 산 주식을 팔지 않는다. */
    fun sellsOnlyAuto(setting: TradeSetting, ledger: Ledger, stockCode: String): Boolean =
        setting.sellScope == SellScope.AUTO_ONLY || stockCode in ledger.excluded

    fun nothingToSell(setting: TradeSetting, ledger: Ledger, stockCode: String) = denied(
        "NOTHING_TO_SELL",
        when {
            setting.sellScope == SellScope.AUTO_ONLY -> "자동매매가 산 수량이 없습니다."
            stockCode in ledger.excluded -> "자동매매에서 제외한 종목이라, 다시 허용하기 전에는 자동매매가 새로 산 수량만 팝니다."
            else -> "팔 수 있는 수량이 없습니다."
        },
    )

    private fun denied(code: String, message: String) = GuardResult.Denied(code, message)

    private const val CLOCK_SKEW_SECONDS = 30
}
