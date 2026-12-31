package com.ats.server.trade

import com.ats.server.domain.trade.entity.*
import com.ats.server.domain.trade.rule.TradeCosts
import com.ats.server.domain.trade.rule.AccountState
import com.ats.server.domain.trade.rule.GuardResult
import com.ats.server.domain.trade.rule.Ledger
import com.ats.server.domain.trade.rule.OrderContext
import com.ats.server.domain.trade.rule.OrderGuard
import com.ats.server.domain.trade.rule.Quote
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.test.assertEquals

class OrderGuardTest {
    private val today = LocalDate.of(2026, 6, 10)
    private val now = today.atTime(10, 0)

    private fun setting(block: TradeSetting.() -> Unit = {}) = TradeSetting(1, mode = TradeMode.MOCK, updatedAt = now).apply(block)
    private fun quote(price: Long = 50_000, at: LocalDateTime = now, halted: Boolean = false, traded: Boolean = true, risk: String? = null) =
        Quote(price.toBigDecimal(), price.toBigDecimal(), at, traded, halted, risk)

    private var nextId = 1L
    private fun order(code: String, side: Side, qty: Long, price: Long, status: OrderStatus = OrderStatus.FILLED, date: LocalDate = today, filled: Long = if (status == OrderStatus.FILLED) qty else 0) =
        TradeOrder(
            id = nextId++, accountId = 1, mode = TradeMode.MOCK, signalId = nextId, idempotencyKey = "k$nextId", stockCode = code, stockName = code, side = side, orderType = OrderType.LIMIT,
            qty = qty, price = price.toBigDecimal(), reason = "", status = status, orderDate = date, requestedAt = date.atTime(9, 30), filledQty = filled, filledPrice = price.toBigDecimal(), updatedAt = now,
        )

    private fun context(
        side: Side = Side.BUY, setting: TradeSetting = setting(), orders: List<TradeOrder> = emptyList(), quote: Quote? = quote(), at: LocalDateTime = now,
        day: MarketDay? = MarketDay(today, true, fetchedAt = now), profit: Long? = 0, orderable: Long? = 10_000_000, available: Long? = 0,
        account: AccountState = AccountState(true, setting.mode != TradeMode.LIVE, true), live: Boolean = false, firstDay: Boolean = false,
    ) = OrderContext(at, setting, account, live, day, firstDay, side, "A", quote, Ledger(orders, today), profit?.toBigDecimal(), orderable, available)

    private fun code(context: OrderContext) = when (val r = OrderGuard.check(context)) {
        is GuardResult.Denied -> r.code
        is GuardResult.Allowed -> "OK:${r.qty}"
    }

    @Test
    fun `한도 안에서 살 수 있는 만큼 지정가로 산다`() {
        assertEquals(GuardResult.Allowed(10, BigDecimal(50_000), OrderType.LIMIT), OrderGuard.check(context()))
        assertEquals("OK:9", code(context(quote = quote(50_001))))
        assertEquals("OK:1", code(context(quote = quote(500_000))))
        assertEquals("LIMIT_AMOUNT", code(context(quote = quote(500_001))))
    }

    @Test
    fun `모드별로 보낼 수 있는 조건이 다르다`() {
        val real = AccountState(true, false, true)
        val confirmed = setting { mode = TradeMode.LIVE; liveConfirmedAt = now }
        assertEquals("MODE_OFF", code(context(setting = setting { mode = TradeMode.OFF })))
        assertEquals("STOPPED", code(context(setting = setting { stopped = true })))
        assertEquals("OK:10", code(context(setting = setting { mode = TradeMode.DRY_RUN }, account = AccountState(true, false, false))))
        assertEquals("ACCOUNT_MISMATCH", code(context(account = real)))
        assertEquals("NO_KEYS", code(context(account = AccountState(true, true, false))))
        assertEquals("ACCOUNT_INACTIVE", code(context(account = AccountState(false, true, true))))
        assertEquals("LIVE_DISABLED", code(context(setting = confirmed, account = real, live = false)))
        assertEquals("LIVE_NOT_CONFIRMED", code(context(setting = setting { mode = TradeMode.LIVE }, account = real, live = true)))
        assertEquals("ACCOUNT_MISMATCH", code(context(setting = confirmed, account = AccountState(true, true, true), live = true)))
        assertEquals("OK:10", code(context(setting = confirmed, account = real, live = true)))
    }

    @ParameterizedTest
    @CsvSource("09:04:59,MARKET_CLOSED", "09:05:00,OK:10", "15:14:59,OK:10", "15:15:00,MARKET_CLOSED", "08:00:00,MARKET_CLOSED", "18:00:00,MARKET_CLOSED")
    fun `주문 시간 경계`(time: LocalTime, expected: String) {
        val at = today.atTime(time)
        assertEquals(expected, code(context(at = at, quote = quote(at = at))))
    }

    @Test
    fun `휴장일이거나 개장일을 모르면 주문하지 않는다`() {
        assertEquals("HOLIDAY", code(context(day = MarketDay(today, false, fetchedAt = now))))
        assertEquals("CALENDAR_UNKNOWN", code(context(day = null)))
        assertEquals("CALENDAR_UNKNOWN", code(context(day = MarketDay(today.minusDays(1), true, fetchedAt = now))))
        // 새해 첫 거래일은 10시, 수능일은 직접 넣은 시간에 연다
        assertEquals("MARKET_CLOSED", code(context(firstDay = true)))
        assertEquals("MARKET_CLOSED", code(context(day = MarketDay(today, true, LocalTime.of(10, 0), LocalTime.of(16, 30), now))))
    }

    @Test
    fun `오래된 시세나 거래할 수 없는 종목은 거부한다`() {
        assertEquals("NO_QUOTE", code(context(quote = null)))
        assertEquals("OK:10", code(context(quote = quote(at = now.minusSeconds(60)))))
        assertEquals("STALE_QUOTE", code(context(quote = quote(at = now.minusSeconds(61)))))
        assertEquals("STALE_QUOTE", code(context(quote = quote(at = today.atTime(15, 59)))), "전날 오후 시각")
        assertEquals("HALTED", code(context(quote = quote(halted = true))))
        assertEquals("NOT_TRADED_YET", code(context(quote = quote(traded = false))))
        assertEquals("RISKY_STOCK", code(context(quote = quote(risk = "관리"))))
        assertEquals("OK:3", code(context(Side.SELL, orders = listOf(order("A", Side.BUY, 3, 40_000)), available = 3, quote = quote(risk = "관리"))), "위험 종목도 팔 수는 있다")
    }

    @Test
    fun `하루 매수 금액과 주문 수를 지킨다`() {
        val old = order("B", Side.BUY, 100, 10_000, date = today.minusDays(1))
        assertEquals("OK:10", code(context(orders = listOf(old))))
        assertEquals("OK:4", code(context(orders = listOf(order("B", Side.BUY, 80, 10_000)))), "하루 100만 중 80만을 썼다")
        assertEquals("LIMIT_AMOUNT", code(context(orders = listOf(order("B", Side.BUY, 100, 10_000)))))
        assertEquals("LIMIT_AMOUNT", code(context(orders = listOf(order("B", Side.BUY, 100, 10_000, OrderStatus.UNKNOWN)))), "결과를 모르는 주문도 체결된 것으로 센다")
        assertEquals("OK:10", code(context(orders = listOf(order("B", Side.BUY, 100, 10_000, OrderStatus.REJECTED)))))
        val two = setting { dailyOrderCount = 2 }
        assertEquals("OK:10", code(context(setting = two, orders = listOf(order("B", Side.BUY, 1, 1), order("C", Side.BUY, 1, 1, OrderStatus.NOT_SENT)))))
        assertEquals("DAILY_COUNT", code(context(setting = two, orders = listOf(order("B", Side.BUY, 1, 1), order("C", Side.BUY, 1, 1, OrderStatus.REJECTED)))))
    }

    @Test
    fun `종목당 한도와 최대 종목 수를 지킨다`() {
        val held = order("A", Side.BUY, 8, 50_000, date = today.minusDays(3))
        assertEquals("OK:2", code(context(orders = listOf(held))))
        val others = (1..5).map { order("S$it", Side.BUY, 1, 1_000, date = today.minusDays(1)) }
        assertEquals("MAX_POSITIONS", code(context(orders = others)))
        assertEquals("OK:2", code(context(orders = others.drop(1) + held)), "이미 가진 종목은 더 살 수 있다")
        val sold = others + order("S1", Side.SELL, 1, 1_000)
        assertEquals("OK:10", code(context(orders = sold)))
    }

    @Test
    fun `같은 종목에 끝나지 않은 주문이 있으면 기다린다`() {
        for (status in listOf(OrderStatus.SENDING, OrderStatus.ACCEPTED, OrderStatus.PARTIAL, OrderStatus.UNKNOWN)) {
            assertEquals("ORDER_IN_PROGRESS", code(context(orders = listOf(order("A", Side.BUY, 1, 1, status, today.minusDays(1))))), status.name)
        }
    }

    @Test
    fun `손실 한도에 닿으면 사지 않지만 팔 수는 있다`() {
        assertEquals("OK:10", code(context(profit = -99_999)))
        assertEquals("LOSS_LIMIT", code(context(profit = -100_000)))
        assertEquals("LOSS_UNKNOWN", code(context(profit = null)))
        assertEquals("LOSS_LIMIT", code(context(setting = setting { lossHaltDate = today })), "회복해도 오늘은 멈춘다")
        assertEquals("OK:10", code(context(setting = setting { lossHaltDate = today.minusDays(1) })))
        assertEquals("OK:3", code(context(Side.SELL, orders = listOf(order("A", Side.BUY, 3, 40_000)), available = 3, profit = -500_000)))
    }

    @Test
    fun `주문가능금액 안에서만 산다`() {
        assertEquals("OK:1", code(context(orderable = 100_000)), "수수료 여유를 빼면 2주는 살 수 없다")
        assertEquals("BALANCE_UNKNOWN", code(context(orderable = null)))
    }

    @Test
    fun `기본은 자동매매가 산 수량만 판다`() {
        val bought = order("A", Side.BUY, 3, 40_000, date = today.minusDays(1))
        val all = setting { sellScope = SellScope.ALL }
        assertEquals("NOTHING_TO_SELL", code(context(Side.SELL, available = 10)))
        assertEquals("OK:3", code(context(Side.SELL, orders = listOf(bought), available = 13)))
        assertEquals("OK:2", code(context(Side.SELL, orders = listOf(bought), available = 2)), "실제 보유가 더 적으면 그만큼만")
        assertEquals("HOLDING_UNKNOWN", code(context(Side.SELL, orders = listOf(bought), available = null)))
        assertEquals("OK:13", code(context(Side.SELL, all, listOf(bought), available = 13)))
        // 모의 실행에서 전체 매도를 두 번 기록하지 않는다
        val dry = setting { mode = TradeMode.DRY_RUN; sellScope = SellScope.ALL }
        assertEquals("OK:13", code(context(Side.SELL, dry, listOf(bought), available = 10)))
        assertEquals("NOTHING_TO_SELL", code(context(Side.SELL, dry, listOf(bought, order("A", Side.SELL, 13, 40_000)), available = 10)))
    }

    @Test
    fun `장부는 일부 매도와 오늘 실현손익을 계산한다`() {
        val ledger = Ledger(
            listOf(
                order("A", Side.BUY, 10, 1_000, date = today.minusDays(1)), order("A", Side.BUY, 10, 2_000),
                order("A", Side.SELL, 5, 1_800),
            ), today,
        )
        val position = ledger.positions.getValue("A")
        assertEquals(15, position.qty)
        assertEquals("22500.00", position.cost.toPlainString()) // 평균 1,500원
        assertEquals("1500", ledger.realizedToday.toPlainString())
        // 어제 산 10주는 전일 종가 1,900원, 오늘 산 10주는 2,000원과 비교한다. 1,800원에 5주를 팔고 지금 1,700원이다.
        assertEquals("-4500", ledger.dayProfit(mapOf("A" to quote(1_700).copy(basePrice = BigDecimal(1_900))))!!.toPlainString())
        assertEquals(null, ledger.dayProfit(emptyMap()), "시세가 없으면 계산하지 않는다")
    }

    @Test
    fun `오늘 손익은 수수료와 세금을 뺀다`() {
        val costs = TradeCosts(BigDecimal("0.001"), BigDecimal("0.002"))
        // 오늘 10주를 1,000원에 사고 1,000원에 팔았다: 매수 수수료 10원, 매도 비용 30원
        val ledger = Ledger(listOf(order("A", Side.BUY, 10, 1_000), order("A", Side.SELL, 10, 1_000)), today, costs)
        assertEquals("-40", ledger.dayProfit(emptyMap())!!.toPlainString())
        assertEquals("-40", ledger.realizedToday.toPlainString())
        assertEquals("-40", ledger.cashFlow.toPlainString())
    }
}
