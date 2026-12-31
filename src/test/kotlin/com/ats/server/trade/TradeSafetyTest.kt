package com.ats.server.trade

import com.ats.server.AutomatedTradingSystemApiApplication
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.stock.service.TechnicalIndicators
import com.ats.server.domain.trade.entity.*
import com.ats.server.domain.trade.repository.TradePositionStopRepository
import com.ats.server.global.config.TradeSchemaCheck
import com.ats.server.infra.kiwoom.client.KiwoomTradeClient
import com.ats.server.support.FakeBrokers
import com.ats.server.support.FakeBrokers.OrderBehavior
import com.ats.server.support.TradeFixture
import com.ats.server.support.TradeFixture.Companion.BASE_DATE
import com.ats.server.support.TradeFixture.Companion.TRADE_DATE
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringApplication
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.util.ReflectionTestUtils
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 독립 검토에서 나온 위험한 상황이 다시 생기지 않는지 확인한다. */
class TradeSafetyTest : TradeTestBase() {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var schema: TradeSchemaCheck
    @Autowired lateinit var stopRepository: TradePositionStopRepository
    @Autowired lateinit var kiwoom: KiwoomTradeClient
    @Autowired lateinit var accountRepository: MemberAccountRepository
    private val base get() = "/api/v1/trade/accounts/$accountId"
    private fun gold() = signals.findAll().single { it.stockCode == GOLD }

    private fun signal(code: String, decision: Decision, date: LocalDate): TradeSignal = signals.save(
        TradeSignal(
            accountId = accountId, baseDate = date, stockCode = code, stockName = code, fromAccount = true, rankNo = null, tradeValue = null, decision = decision, reason = "테스트 신호",
            closePrice = null, shortValue = null, longValue = null, rsi = null, status = SignalStatus.WAITING, createdAt = clock.now, updatedAt = clock.now,
        )
    )

    private fun bought(code: String, qty: Long, price: Long, date: LocalDate, mode: TradeMode = TradeMode.MOCK, at: LocalDateTime = date.atTime(10, 0)): TradeOrder = orders.save(
        TradeOrder(
            accountId = accountId, mode = mode, signalId = 0, idempotencyKey = "old-$code", stockCode = code, stockName = code, side = Side.BUY, orderType = OrderType.LIMIT,
            qty = qty, price = price.toBigDecimal(), reason = "", status = OrderStatus.FILLED, orderDate = date, requestedAt = at, filledQty = qty, filledPrice = price.toBigDecimal(), updatedAt = at,
        )
    )

    /** 골든크로스로 산 것이 체결된 상태 */
    private fun boughtGold(): Long {
        goldenSignal()
        executor.run(accountId)
        at(10, 5)
        executor.run(accountId)
        assertEquals(OrderStatus.FILLED, order().status)
        return order().qty
    }

    private fun sellNextDay() {
        signals.deleteAll()
        signal(GOLD, Decision.SELL, TRADE_DATE)
        at(10, 0, day = 1)
        executor.run(accountId)
    }
    private fun sells() = fake.orderCalls().filter { it.api == "kt10001" }

    // ---------- 신호 ----------

    @Test
    fun `P1-1 신호는 원주가가 아니라 수정주가로 계산한다`() {
        // DB에는 권리락으로 20% 떨어진 원주가가 있고, 수정주가로는 아무 변화가 없다
        val days = TradeFixture.tradingDays(60)
        val raw = List(59) { 10_000L } + 8_000L
        fixture.stock(GOLD, "권리락전자", raw, 1_000_000)
        fake.adjustedBars[GOLD] = days.zip(List(60) { 8_000L })
        mode(TradeMode.MOCK)
        signalService.analyze(accountId)
        assertEquals(Decision.NONE, gold().decision, gold().reason)
        assertEquals(8_000, gold().longValue!!.toInt())
    }

    @Test
    fun `P1-2 거래정지가 있던 종목은 판단하지 않는다`() {
        val days = TradeFixture.tradingDays(60)
        fixture.stock(GOLD, "거래재개", List(59) { 10_000L } + 7_500L, 1_000_000)
        jdbc.update("update stock_daily set volume = 0 where stock_code = ? and base_date < ?", GOLD, BASE_DATE)
        fake.zeroVolumeDays[GOLD] = days.dropLast(1).toSet()
        mode(TradeMode.MOCK)
        signalService.analyze(accountId)
        assertEquals(Decision.EXCLUDED, gold().decision, gold().reason)
    }

    @Test
    fun `P1-2 가격 변화가 없으면 RSI는 50이다`() {
        assertEquals(50.0, TechnicalIndicators.rsi(List(20) { 10_000.0 }, 14))
        assertEquals(100.0, TechnicalIndicators.rsi(List(20) { 10_000.0 + it }, 14))
        assertEquals(0.0, TechnicalIndicators.rsi(List(20) { 10_000.0 - it }, 14))
    }

    // ---------- 직접 매도와 잔고 불일치 ----------

    @Test
    fun `P1-3 직접 판 뒤 다시 산 주식은 자동으로 팔지 않는다`() {
        val qty = boughtGold()
        at(11, 0)
        fake.manual(GOLD, "매도", qty)
        executor.run(accountId)
        at(13, 0)
        fake.manual(GOLD, "매수", qty * 2)
        executor.run(accountId)
        sellNextDay()
        assertEquals(0, sells().size, "사용자가 산 주식이다")
    }

    @Test
    fun `P1-3 동기화하지 못한 날에 직접 판 것도 반영한다`() {
        val qty = boughtGold()
        at(11, 0)
        fake.manual(GOLD, "매도", qty)
        fake.manual(GOLD, "매수", qty * 2)
        // 서버가 꺼져 있다가 다음 날 켜졌다
        sellNextDay()
        assertEquals(0, sells().size)
    }

    /** 자동매매분을 믿을 수 없어 멈춘 뒤 사용자가 제외한 상태. 계좌에는 직접 산 30주가 더 있고, 매도 신호가 기다리고 있다. */
    private fun releasedWithManualShares(scope: SellScope): Pair<Long, String> {
        val held = boughtGold() + 30
        fake.holdings.getValue(GOLD).qty = 1
        at(10, 10)
        executor.run(accountId)
        fake.holdings.getValue(GOLD).qty = held
        scope(scope)
        sellNextDay()
        assertContains(codes(), "POSITION_STOPPED")
        assertEquals(0, sells().size)
        val token = login()
        assertEquals(200, call("POST", "$base/positions/$GOLD/release", token).first)
        at(10, 1, day = 1)
        executor.run(accountId)
        return held to token
    }

    private fun scope(scope: SellScope) = settings.findById(accountId).orElseThrow().let { it.sellScope = scope; settings.save(it) }
    private fun soldQty() = sells().map { it.body!!["ord_qty"].asLong() }
    private fun holding(token: String) = call("GET", base, token).second["holdings"].single { it["stockCode"].asText() == GOLD }

    @Test
    fun `제외한 종목은 매도 대상이 전체 보유여도 다시 허용할 때까지 팔지 않는다`() {
        val (held, token) = releasedWithManualShares(SellScope.ALL)
        assertEquals(emptyList(), soldQty(), "제외할 때 지금 가진 수량은 자동으로 팔지 않는다고 알렸다")
        assertContains(codes(), "NOTHING_TO_SELL")
        assertEquals(false, call("GET", "$base/signals", token).second["signals"].single()["actionable"].asBoolean())
        assertEquals(true, holding(token)["sellExcluded"].asBoolean())

        // 매도 대상을 바꿨다가 되돌려도 다시 허용한 것이 아니다
        scope(SellScope.AUTO_ONLY)
        assertEquals(false, holding(token)["sellExcluded"].asBoolean())
        assertEquals(400, call("POST", "$base/positions/$GOLD/allow-sell", token).first)
        scope(SellScope.ALL)
        at(10, 2, day = 1)
        executor.run(accountId)
        assertEquals(emptyList(), soldQty())

        // 사용자가 이 종목을 분명히 다시 허용하면 전체 보유를 판다
        assertEquals(200, call("POST", "$base/positions/$GOLD/allow-sell", token).first)
        assertEquals(400, call("POST", "$base/positions/$GOLD/allow-sell", token).first)
        assertEquals(false, holding(token)["sellExcluded"].asBoolean())
        assertEquals(true, call("GET", "$base/signals", token).second["signals"].single()["actionable"].asBoolean())
        at(10, 3, day = 1)
        executor.run(accountId)
        assertEquals(listOf(held), soldQty())
    }

    @Test
    fun `제외한 종목은 매도 대상이 자동매매분이면 팔지 않는다`() {
        val (_, token) = releasedWithManualShares(SellScope.AUTO_ONLY)
        assertEquals(emptyList(), soldQty())
        assertEquals(false, call("GET", "$base/signals", token).second["signals"].single()["actionable"].asBoolean())
    }

    @Test
    fun `제외한 뒤 자동매매가 새로 산 수량은 전체 보유에서도 그만큼만 판다`() {
        releasedWithManualShares(SellScope.ALL)
        bought(GOLD, 5, 10_000, TRADE_DATE.plusDays(1), at = clock.now)
        at(10, 2, day = 1)
        executor.run(accountId)
        assertEquals(listOf(5L), soldQty())
    }

    @Test
    fun `모의 실행으로 바꿔도 제외한 종목의 직접 산 수량은 판 것으로 기록하지 않는다`() {
        releasedWithManualShares(SellScope.ALL)
        settings.save(settings.findById(accountId).orElseThrow().also { it.mode = TradeMode.DRY_RUN })
        at(10, 2, day = 1)
        executor.run(accountId)
        assertEquals(emptyList(), orders.findAll().filter { it.side == Side.SELL })
    }

    @Test
    fun `다시 허용한 종목도 또 멈춰서 제외하면 팔지 않는다`() {
        releasedWithManualShares(SellScope.ALL)
        val token = login()
        assertEquals(200, call("POST", "$base/positions/$GOLD/allow-sell", token).first)
        stopRepository.save(TradePositionStop(accountId = accountId, mode = TradeMode.MOCK, stockCode = GOLD, stockName = "골든전자", reason = "테스트", stoppedAt = clock.now))
        at(10, 2, day = 1)
        assertEquals(200, call("POST", "$base/positions/$GOLD/release", token).first)
        executor.run(accountId)
        assertEquals(emptyList(), soldQty())
    }

    @Test
    fun `P1-3 잔고가 자동매매분보다 적으면 멈추고, 제외할 때까지 풀리지 않는다`() {
        val qty = boughtGold()
        // 주문내역은 그대로인데 잔고만 줄었다 (출고, 액면병합 등)
        fake.holdings.getValue(GOLD).qty = 1
        at(10, 10)
        executor.run(accountId)
        fake.holdings.getValue(GOLD).qty = qty * 3
        sellNextDay()
        assertEquals(0, sells().size, "그 뒤에 늘어난 수량은 누구 것인지 알 수 없다")

        val token = login()
        val stopped = call("GET", base, token).second["stoppedPositions"].single()
        assertEquals(GOLD, stopped["stockCode"].asText())
        assertContains(stopped["reason"].asText(), "1주")
        assertEquals(200, call("POST", "$base/positions/$GOLD/release", token).first)
        assertEquals(0, call("GET", base, token).second["stoppedPositions"].size())
        assertEquals(400, call("POST", "$base/positions/$GOLD/release", token).first)
        at(10, 1, day = 1)
        executor.run(accountId)
        assertEquals(0, sells().size, "제외한 수량은 팔지 않는다")
        assertContains(codes(), "NOTHING_TO_SELL")
    }

    @Test
    fun `P1-3 모의투자를 초기화하면 자동 매도를 멈춘다`() {
        val qty = boughtGold()
        fake.orders.clear(); fake.holdings.clear()
        fake.manual(GOLD, "매수", qty)
        at(10, 10)
        executor.run(accountId)
        sellNextDay()
        assertEquals(0, sells().size)
        assertContains(codes(), "POSITION_STOPPED")
    }

    @Test
    fun `P1-3 앱 키를 바꾸면 전에 산 종목의 자동 매도를 멈춘다`() {
        boughtGold()
        assertEquals(200, call("PUT", "/api/v1/accounts/$accountId", login(), mapOf("apiKey" to "changed-key")).first)
        mode(TradeMode.MOCK)
        sellNextDay()
        assertEquals(0, sells().size)
        assertContains(codes(), "POSITION_STOPPED")
    }

    // ---------- 취소와 확인 필요 ----------

    @Test
    fun `P1-4 취소가 확인되지 않으면 남은 수량이 0이어도 한도에 포함한다`() {
        fixture.stock(GOLD, "골든전자", TradeFixture.golden(), 1_000_000)
        fixture.stock(DEAD, "골든화학", TradeFixture.golden(), 900_000)
        mode(TradeMode.MOCK) { dailyBuyAmount = 500_000; maxPositions = 1 }
        signalService.analyze(accountId)
        fake.behavior = OrderBehavior.KEEP_OPEN
        fake.hideRemaining = true
        executor.run(accountId)
        at(10, 1)
        executor.run(accountId)
        assertEquals(1, fake.orderCalls().size, "첫 주문이 아직 살아 있다")
        assertEquals(OrderStatus.ACCEPTED, order().status)
    }

    @Test
    fun `P1-5 키움 시계가 느려도 응답을 놓친 주문을 찾는다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.ACCEPT_BUT_HANG
        fake.clockSkewSeconds = -6
        executor.run(accountId)
        assertEquals(OrderStatus.UNKNOWN, order().status)
        at(10, 1)
        executor.run(accountId)
        assertEquals(OrderStatus.FILLED, order().status)
    }

    @Test
    fun `P1-5 비슷한 주문이 있으면 접수 안 됨으로 처리할 수 없고 번호로 연결한다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.ACCEPT_BUT_HANG
        fake.clockSkewSeconds = -300 // 자동으로 맞추기에는 시각이 너무 다르다
        executor.run(accountId)
        at(10, 3)
        executor.run(accountId)
        assertEquals(OrderStatus.UNKNOWN, order().status)

        val token = login()
        val path = "$base/orders/${order().id}"
        val (status, answer) = call("POST", "$path/not-placed", token)
        assertEquals(400, status, answer.toString())
        assertContains(answer["message"].asText(), fake.orders.single().no)
        assertEquals(OrderStatus.UNKNOWN, order().status)

        assertEquals(listOf(fake.orders.single().no), call("GET", "$path/candidates", token).second.map { it["orderNo"].asText() })
        assertEquals(400, call("POST", "$path/link", token, mapOf("orderNo" to "999")).first)
        assertEquals(200, call("POST", "$path/link", token, mapOf("orderNo" to fake.orders.single().no.padStart(7, '0'))).first)
        assertEquals(OrderStatus.FILLED, order().status)
        assertEquals(1, fake.orderCalls().size)
    }

    @Test
    fun `P1-5 키움 내역을 읽지 못하면 접수 안 됨으로 처리하지 않는다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.HANG_WITHOUT_ACCEPT
        executor.run(accountId)
        at(10, 5)
        fake.kiwoomReadFails = true
        assertEquals(400, call("POST", "$base/orders/${order().id}/not-placed", login()).first)
        assertEquals(OrderStatus.UNKNOWN, order().status)
    }

    // ---------- 하루 손실 ----------

    @Test
    fun `P1-6 오래전에 싸게 산 것을 전일 종가보다 낮게 팔면 오늘 손실이다`() {
        goldenSignal(TradeMode.MOCK) { perStockAmount = 5_000_000 }
        // 5,000원에 산 100주. 전일 종가 10,000원, 오늘 7,500원에 매도 → 매입가로는 +25만, 오늘로는 -25만
        bought(FLAT, 100, 5_000, BASE_DATE.minusDays(20))
        fake.holdings[FLAT] = com.ats.server.support.FakeBrokers.Holding(100, "보합상사", 5_000)
        fake.prices[FLAT] = 7_500
        broker.sync(accountId)
        orders.save(
            TradeOrder(
                accountId = accountId, mode = TradeMode.MOCK, signalId = 0, idempotencyKey = "sold", stockCode = FLAT, stockName = "보합상사", side = Side.SELL, orderType = OrderType.MARKET, qty = 100, price = BigDecimal(7_500), reason = "",
                status = OrderStatus.FILLED, orderDate = TRADE_DATE, requestedAt = clock.now.minusMinutes(5), filledQty = 100, filledPrice = BigDecimal(7_500), updatedAt = clock.now,
            )
        )
        fake.holdings.clear()
        executor.run(accountId)
        assertEquals(0, fake.orderCalls().size)
        assertContains(codes(), "LOSS_LIMIT")
    }

    // ---------- 되돌리기와 기동 ----------

    @Test
    fun `P1-7 1단계가 쓰는 token 테이블에는 아무것도 쓰지 않는다`() {
        jdbc.execute("create table if not exists token (token_id bigint auto_increment primary key, token varchar(1000) not null, token_type varchar(200) not null, expired_dt timestamp, api_name varchar(50), member_id varchar(50), created_at timestamp, updated_at timestamp)")
        goldenSignal()
        executor.run(accountId)
        assertTrue(fake.calls.any { it.api == "token" } && fake.calls.any { it.api == "tokenP" }, "키움과 한투 토큰을 모두 받았다")
        assertEquals(0, jdbc.queryForObject("select count(*) from token", Int::class.java))
    }

    @Test
    fun `P1-8 db 002를 실행하지 않은 DB에서는 기동하지 않는다`() {
        val error = assertThrows<Exception> {
            SpringApplication(AutomatedTradingSystemApiApplication::class.java).run(
                "--spring.config.location=classpath:/ats-test.yml", "--spring.datasource.url=jdbc:h2:mem:empty;MODE=MySQL", "--spring.jpa.hibernate.ddl-auto=none", "--server.port=0",
            ).close()
        }
        assertContains(generateSequence<Throwable>(error) { it.cause }.map { it.message.orEmpty() }.joinToString(), "db/002_autotrade.sql")
    }

    // ---------- P2 ----------

    @Test
    fun `하루 주문 수를 다 써도 매도는 한다`() {
        val qty = boughtGold()
        settings.findById(accountId).get().let { it.dailyOrderCount = 1; settings.save(it) }
        signals.deleteAll()
        signal(GOLD, Decision.SELL, BASE_DATE)
        at(10, 10)
        executor.run(accountId)
        assertEquals(qty.toString(), sells().single().body!!["ord_qty"].asText())
    }

    @Test
    fun `요청 초과로 거부된 매도만 다시 내고, 매수와 다른 거부는 다시 내지 않는다`() {
        val qty = boughtGold()
        fake.behavior = OrderBehavior.TOO_MANY
        sellNextDay()
        assertEquals(OrderStatus.THROTTLED, orders.findAll().last().status)
        fake.behavior = OrderBehavior.FILL
        at(10, 1, day = 1)
        executor.run(accountId)
        executor.run(accountId)
        assertEquals(2, sells().size)
        assertEquals(1, fake.orders.count { it.side == "매도" })
        assertEquals(qty, fake.orders.single { it.side == "매도" }.filled)
    }

    @Test
    fun `요청 초과가 이어지면 세 번까지만 낸다`() {
        boughtGold()
        fake.behavior = OrderBehavior.TOO_MANY
        sellNextDay()
        repeat(5) { at(10, 1 + it, day = 1); executor.run(accountId) }
        assertEquals(3, sells().size)
    }

    @Test
    fun `요청 초과로 거부된 매수는 다시 내지 않는다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.TOO_MANY
        repeat(3) { at(10, it); executor.run(accountId) }
        assertEquals(1, fake.orderCalls().size)
    }

    @Test
    fun `다른 회원이 같은 계좌나 같은 앱 키를 등록해도 한 번만 주문한다`() {
        goldenSignal()
        val other = fixture.member("other@test.dev")
        val sameNumber = fixture.account(other, key = "another-key", number = "5000-0001-11")
        val sameKey = fixture.account(other, number = "7000-0001")
        for (copy in listOf(sameNumber, sameKey)) {
            settings.save(TradeSetting(copy.memberAccountId!!, TradeMode.MOCK, updatedAt = clock.now))
            signalService.analyze(copy.memberAccountId!!)
            executor.run(copy.memberAccountId!!)
        }
        executor.run(accountId)
        assertEquals(1, fake.orderCalls().size)

        settings.save(TradeSetting(sameKey.memberAccountId!!, TradeMode.OFF, updatedAt = clock.now))
        val (status, answer) = call("POST", "/api/v1/trade/accounts/${sameKey.memberAccountId}/mode", login("other@test.dev"), mapOf("mode" to "MOCK"))
        assertEquals(400, status, answer.toString())
    }

    @Test
    fun `모의 실행은 실제 잔고가 아니라 가상 현금으로 산다`() {
        goldenSignal(TradeMode.DRY_RUN)
        fake.cash = 0
        executor.run(accountId)
        assertEquals(OrderStatus.FILLED, order().status, codes().toString())
        val left = call("GET", base, login()).second["virtualCashLeft"].asLong()
        val paid = (order().price * order().qty.toBigDecimal()).toLong()
        assertTrue(left in 10_000_000 - paid - 1_000 until 10_000_000 - paid, "수수료까지 뺀다: $left")

        orders.deleteAll(); logs.deleteAll()
        gold().let { it.status = SignalStatus.WAITING; signals.save(it) }
        mode(TradeMode.DRY_RUN) { virtualCash = 1_000 }
        fake.cash = 10_000_000
        executor.run(accountId)
        assertEquals(0, orders.count())
        assertContains(codes(), "LIMIT_AMOUNT")
    }

    @Test
    fun `한투가 응답하지 않으면 기다리지 않고 주문하지 않는다`() {
        goldenSignal()
        fake.kisHangs = true
        val start = System.nanoTime()
        executor.run(accountId)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_900, "가짜 서버가 끊기 전에 먼저 끊는다")
        assertEquals(0, fake.orderCalls().size)
        assertContains(codes(), "NO_QUOTE")
    }

    @Test
    fun `실거래가 아닌 보유분만 모의 실행으로 표시한다`() {
        boughtGold()
        fake.holdings.clear()
        broker.sync(accountId)
        val token = login()
        assertEquals(false, call("GET", base, token).second["holdings"].single()["simulated"].asBoolean())
        orders.deleteAll()
        bought(GOLD, 3, 1_000, BASE_DATE, TradeMode.DRY_RUN)
        mode(TradeMode.DRY_RUN)
        assertEquals(true, call("GET", base, token).second["holdings"].single()["simulated"].asBoolean())
    }

    // ---------- 수정분 재검토에서 나온 것 ----------

    @Test
    fun `재검토 P1 한 키움 주문번호는 같은 날 한 주문에만 저장된다`() {
        fun order(code: String, date: LocalDate, mode: TradeMode = TradeMode.MOCK) = bought(code, 1, 1_000, date, mode).also { it.brokerOrderNo = "77"; orders.saveAndFlush(it) }
        order("A", TRADE_DATE)
        order("B", BASE_DATE) // 번호는 날마다 다시 쓴다
        order("C", TRADE_DATE, TradeMode.LIVE)
        bought("D", 1, 1_000, TRADE_DATE); bought("E", 1, 1_000, TRADE_DATE) // 번호가 아직 없는 주문은 여러 개일 수 있다
        assertThrows<DataIntegrityViolationException> { order("F", TRADE_DATE) }
    }

    @Test
    fun `재검토 P1 유일 제약이 없는 DB에서는 기동하지 않는다`() {
        val columns = "account_id, mode, order_date, broker_order_no"
        jdbc.execute("alter table trade_order drop constraint uk_trade_order_broker_no")
        try {
            assertContains(assertThrows<IllegalStateException> { schema.afterPropertiesSet() }.message!!, "유일 제약 없음")
        } finally {
            jdbc.execute("alter table trade_order add constraint uk_trade_order_broker_no unique ($columns)")
        }
        schema.afterPropertiesSet()
    }

    @Test
    fun `재검토 P2-1 오래 못 본 뒤 두 번째 읽기가 실패해도 확인 불가 판단이 남는다`() {
        val qty = boughtGold()
        // 서버가 꺼진 사이 직접 팔고 다시 샀다
        at(11, 0)
        fake.manual(GOLD, "매도", qty)
        fake.manual(GOLD, "매수", qty * 2)
        at(10, 0, day = 40)
        market.refreshCalendar()
        val synced = balances.findById(accountId).get().syncedAt
        var reads = 0
        fake.before["kt00001"] = { if (++reads == 2) fake.kiwoomReadFails = true }
        assertEquals(null, broker.sync(accountId))
        assertEquals(2, reads)
        assertEquals(synced, balances.findById(accountId).get().syncedAt, "확인이 끝나지 않았다")

        fake.before.clear(); fake.kiwoomReadFails = false
        at(10, 1, day = 40)
        signals.deleteAll()
        signal(GOLD, Decision.SELL, clock.now.toLocalDate().minusDays(3)) // 7월 20일(월)의 전 거래일
        executor.run(accountId)
        assertEquals(0, sells().size, "사용자가 산 주식이다")
        assertEquals(clock.now, balances.findById(accountId).get().syncedAt)
    }

    private fun analyzeHalted(closes: List<Long>, halted: IntRange): TradeSignal {
        fixture.stock(GOLD, "거래정지전자", closes, 1_000_000)
        fake.zeroVolumeDays[GOLD] = TradeFixture.tradingDays(closes.size).slice(halted).toSet()
        mode(TradeMode.MOCK)
        signalService.analyze(accountId)
        return gold()
    }

    @Test
    fun `재검토 P2-2 계산에 쓰지 않는 오래전 거래정지는 매도 신호를 막지 않는다`() {
        val signal = analyzeHalted(TradeFixture.dead(), 5..9)
        assertEquals(Decision.SELL, signal.decision, signal.reason)
    }

    @Test
    fun `재검토 P2-2 계산 기간에 거래정지나 재개 급락이 걸치면 여전히 판단하지 않는다`() {
        // 60일 중 마지막 21일을 쓴다. 정지가 끝난 뒤 20일뿐이면 판단하지 않고, 21일이 되면 정지 전후의 값은 쓰지 않는다.
        val resumed = List(35) { 10_000L } + List(25) { 7_200L - it * 10 }
        assertEquals(Decision.EXCLUDED, analyzeHalted(resumed, 30..39).decision)
        prepare()
        val signal = analyzeHalted(List(39) { 10_000L } + List(21) { 7_200L }, 30..38)
        assertEquals(Decision.NONE, signal.decision, signal.reason)
        assertEquals(7_200, signal.longValue!!.toInt(), "정지 전 가격이 평균에 들어가지 않는다")
        prepare()
        assertEquals(Decision.EXCLUDED, analyzeHalted(List(59) { 10_000L } + 7_500L, 50..58).decision, "재개한 날의 급락을 과매도로 사지 않는다")
    }

    /** 첫 매도가 확실히 접수되지 않은 뒤, 고쳐지면 한 번만 판다. */
    private fun assertRetried(qty: Long, sentBefore: Int) {
        assertEquals(sentBefore, sells().size)
        assertEquals(SignalStatus.WAITING, gold().status, gold().statusReason)
        at(10, 1, day = 1)
        executor.run(accountId)
        at(10, 2, day = 1)
        executor.run(accountId)
        assertEquals(sentBefore + 1, sells().size)
        assertEquals(qty, fake.orders.single { it.side == "매도" }.filled)
    }

    @Test
    fun `재검토 P2-3 토큰이 거부된 매도는 새 토큰으로 다시 낸다`() {
        val qty = boughtGold()
        fake.behavior = OrderBehavior.REJECT_TOKEN
        sellNextDay()
        fake.behavior = OrderBehavior.FILL
        assertRetried(qty, sentBefore = 1)
        assertEquals(2, sells().map { it.auth }.distinct().size)
    }

    @Test
    fun `재검토 P2-3 연결하지 못한 매도는 다시 낸다`() {
        val qty = boughtGold()
        val url = ReflectionTestUtils.getField(kiwoom, "mockUrl")
        // 잔고까지 읽은 뒤 주문할 때 연결이 거부된다
        fake.before["kt00018"] = { ReflectionTestUtils.setField(kiwoom, "mockUrl", "http://127.0.0.1:9") }
        try {
            sellNextDay()
        } finally {
            fake.before.clear()
            ReflectionTestUtils.setField(kiwoom, "mockUrl", url)
        }
        assertRetried(qty, sentBefore = 0)
    }

    @Test
    fun `재검토 P2-3 계속 거부되면 세 번까지만 낸다`() {
        boughtGold()
        fake.behavior = OrderBehavior.REJECT_TOKEN
        sellNextDay()
        repeat(5) { at(10, 1 + it, day = 1); executor.run(accountId) }
        assertEquals(3, sells().size)
        assertEquals(SignalStatus.ORDERED, gold().status)
    }

    @Test
    fun `재검토 P2-3 접수됐을 수 있는 매도는 다시 보내지 않는다`() {
        val responses = listOf(OrderBehavior.HANG_WITHOUT_ACCEPT, OrderBehavior.ACCEPT_BUT_HANG, OrderBehavior.ACCEPT_BUT_503)
        for ((i, behavior) in responses.withIndex()) {
            if (i > 0) prepare()
            boughtGold()
            fake.behavior = behavior
            fake.clockSkewSeconds = -300 // 자동으로 맞춰지지 않게 한다
            sellNextDay()
            assertEquals(OrderStatus.UNKNOWN, orders.findAll().last().status, "$behavior")
            fake.behavior = OrderBehavior.FILL
            repeat(4) { at(10, 1 + it, day = 1); executor.run(accountId) }
            assertEquals(1, sells().size, "$behavior")
            assertEquals(OrderStatus.UNKNOWN, orders.findAll().last().status, "$behavior")
        }
    }

    // ---------- 3차 검토에서 나온 것 ----------

    /** 매수가 끝나지 않은 채 서버가 꺼지고, 그 사이 전부 체결된다. 주문 수량을 돌려준다. */
    private fun buyThenOff(behavior: OrderBehavior, status: OrderStatus): Long {
        goldenSignal()
        fake.behavior = behavior
        executor.run(accountId)
        fake.behavior = OrderBehavior.FILL
        assertEquals(status, order().status)
        fake.fillOpenOrders()
        return order().qty
    }

    /** 서버가 꺼진 날 사용자가 자동매매분을 직접 팔고 자기 돈으로 다시 샀다. */
    private fun manualSwap(qty: Long, day: Long) {
        fake.manual(GOLD, "매도", qty, TRADE_DATE.plusDays(day).atTime(11, 0))
        fake.manual(GOLD, "매수", qty * 2, TRADE_DATE.plusDays(day).atTime(13, 0))
    }

    /** 서버가 다시 켜진 날 매도 신호가 있어도 사용자의 주식은 팔지 않는다. */
    private fun assertNoSell(day: Long, previousOpenDay: Long) {
        at(10, 1, day)
        signals.deleteAll()
        signal(GOLD, Decision.SELL, TRADE_DATE.plusDays(previousOpenDay))
        executor.run(accountId)
        at(10, 5, day)
        executor.run(accountId)
        assertEquals(0, sells().size, "사용자가 산 주식이다")
    }

    @Test
    fun `3차 P2-1 접수 상태로 서버가 꺼진 날 직접 판 것도 반영한다`() {
        manualSwap(buyThenOff(OrderBehavior.KEEP_OPEN, OrderStatus.ACCEPTED), day = 1)
        assertNoSell(day = 2, previousOpenDay = 1)
        assertEquals(OrderStatus.FILLED, order().status)
    }

    @Test
    fun `3차 P2-1 확인 필요 상태로 서버가 꺼진 날 직접 판 것도 반영한다`() {
        manualSwap(buyThenOff(OrderBehavior.ACCEPT_BUT_HANG, OrderStatus.UNKNOWN), day = 1)
        assertNoSell(day = 2, previousOpenDay = 1)
        assertEquals(OrderStatus.FILLED, order().status)
    }

    @Test
    fun `3차 P2-1 여러 날 꺼져 있어도 그 사이 직접 판 것을 반영한다`() {
        manualSwap(buyThenOff(OrderBehavior.KEEP_OPEN, OrderStatus.ACCEPTED), day = 5) // 6월 15일(월)
        assertNoSell(day = 8, previousOpenDay = 7)
    }

    @Test
    fun `3차 P2-1 일부 체결분을 다 판 뒤 꺼진 사이 나머지가 체결되어도 직접 판 것을 반영한다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.KEEP_OPEN
        executor.run(accountId)
        val sent = fake.orders.single()
        sent.filled = 1; sent.remaining -= 1; sent.filledPrice = sent.price
        fake.holdings[GOLD] = FakeBrokers.Holding(1, "골든전자", sent.price)
        fake.manual(GOLD, "매도", 1, clock.now.plusMinutes(1))
        at(10, 5)
        executor.run(accountId)
        assertEquals(OrderStatus.PARTIAL, order().status)
        fake.fillOpenOrders()
        manualSwap(order().qty - 1, day = 1)
        assertNoSell(day = 2, previousOpenDay = 1)
    }

    @Test
    fun `3차 P2-1 지난 날을 읽다가 실패하면 다음에 그 날부터 다시 읽는다`() {
        manualSwap(buyThenOff(OrderBehavior.KEEP_OPEN, OrderStatus.ACCEPTED), day = 1)
        at(10, 0, day = 2)
        val synced = balances.findById(accountId).get().syncedAt
        var reads = 0
        fake.before["kt00007"] = { if (++reads == 2) fake.kiwoomReadFails = true }
        assertEquals(null, broker.sync(accountId))
        assertEquals(synced, balances.findById(accountId).get().syncedAt)
        fake.before.clear(); fake.kiwoomReadFails = false
        assertNoSell(day = 2, previousOpenDay = 1)
    }

    @Test
    fun `3차 P2-1 끝나지 않은 매수를 31일 넘게 못 봤으면 그 종목을 멈춘다`() {
        manualSwap(buyThenOff(OrderBehavior.KEEP_OPEN, OrderStatus.ACCEPTED), day = 1)
        at(10, 0, day = 40)
        market.refreshCalendar()
        assertNoSell(day = 40, previousOpenDay = 37)
        assertEquals(GOLD, stopRepository.findAll().single().stockCode)
    }

    @Test
    fun `3차 P2-1 31일 넘게 못 본 확인 필요 매수는 나중에 연결해도 팔지 않는다`() {
        fake.clockSkewSeconds = -300 // 자동으로 맞춰지지 않아 사용자가 직접 연결한다
        val qty = buyThenOff(OrderBehavior.ACCEPT_BUT_HANG, OrderStatus.UNKNOWN)
        val number = fake.orders.single().no
        manualSwap(qty, day = 1)
        at(10, 0, day = 40)
        market.refreshCalendar()
        executor.run(accountId)
        assertEquals(200, call("POST", "$base/orders/${order().id}/link", login(), mapOf("orderNo" to number)).first)
        assertEquals(OrderStatus.FILLED, order().status)
        assertNoSell(day = 40, previousOpenDay = 37)
    }

    @Test
    fun `3차 P2-2 자동매매 보유 종목을 판단하지 않으면 보유 종목과 신호에 이유를 알린다`() {
        bought(GOLD, 3, 10_000, BASE_DATE.minusDays(1))
        fake.holdings[GOLD] = FakeBrokers.Holding(3, "거래정지전자", 10_000)
        fake.holdings[FLAT] = FakeBrokers.Holding(5, "직접산전자", 10_000)
        fixture.stock(FLAT, "직접산전자", TradeFixture.flat(), 500_000)
        fake.zeroVolumeDays[FLAT] = setOf(BASE_DATE.minusDays(1))
        val signal = analyzeHalted(TradeFixture.flat(), 50..55)
        broker.sync(accountId)
        stopRepository.deleteAll() // 처음 동기화라 멈춘 것을 치운다
        assertEquals(Decision.EXCLUDED, signal.decision)
        signalService.analyze(accountId)

        val token = login()
        fun skipped() = call("GET", base, token).second["holdings"].associate { it["stockCode"].asText() to it["sellSkippedReason"].textValue() }
        fun skippedSignals() = call("GET", "$base/signals", token).second["signals"].filter { it["sellSkipped"].asBoolean() }.map { it["stockCode"].asText() }
        assertEquals(mapOf(GOLD to signal.reason, FLAT to null), skipped(), "자동으로 팔지 않는 종목에는 띄우지 않는다")
        assertEquals(listOf(GOLD), skippedSignals())

        settings.findById(accountId).get().let { it.sellScope = SellScope.ALL; settings.save(it) }
        assertEquals(setOf(GOLD, FLAT), skippedSignals().toSet())
        assertEquals(2, skipped().values.filterNotNull().size)

        // 판단할 수 있게 되면 사라진다
        settings.findById(accountId).get().let { it.sellScope = SellScope.AUTO_ONLY; settings.save(it) }
        fake.zeroVolumeDays.clear()
        signalService.analyze(accountId)
        assertEquals(emptyList(), skippedSignals())
        assertEquals(null, skipped()[GOLD])
    }
}
