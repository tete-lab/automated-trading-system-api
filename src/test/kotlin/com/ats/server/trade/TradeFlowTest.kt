package com.ats.server.trade

import com.ats.server.domain.trade.entity.*
import com.ats.server.domain.trade.service.TradeScheduler
import com.ats.server.support.FakeBrokers.Holding
import com.ats.server.support.FakeBrokers.OrderBehavior
import com.ats.server.support.TradeFixture
import com.ats.server.support.TradeFixture.Companion.BASE_DATE
import com.ats.server.support.TradeFixture.Companion.TRADE_DATE
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 서버에서 실거래를 허용하지 않은 기본 상태. 가짜 키움, 한투 서버로 전체 흐름을 확인한다. */
class TradeFlowTest : TradeTestBase() {
    @Autowired lateinit var scheduler: TradeScheduler

    // ---------- 전체 흐름 ----------

    @Test
    fun `추천 매수부터 체결, 매도까지 모의투자로 이어진다`() {
        val signal = goldenSignal()
        assertEquals(Decision.BUY, signal.decision, signal.reason)
        assertContains(signal.reason, "골든크로스")

        scheduler.trade()
        val buy = order()
        assertEquals(OrderStatus.ACCEPTED, buy.status, buy.message)
        assertEquals(OrderType.LIMIT, buy.orderType)
        assertTrue(buy.price * buy.qty.toBigDecimal() <= 500_000.toBigDecimal())
        val sent = fake.orderCalls().single()
        assertEquals("kiwoom-mock", sent.server)
        assertEquals("kt10000", sent.api)
        assertEquals(buy.qty.toString(), sent.body!!["ord_qty"].asText())
        assertEquals("KRX", sent.body["dmst_stex_tp"].asText())

        at(10, 1)
        scheduler.trade()
        assertEquals(OrderStatus.FILLED, order().status)
        assertEquals(buy.qty, order().filledQty)
        assertEquals(1, fake.orderCalls().size, "같은 신호로 다시 사지 않는다")

        // 다음 날: 데드크로스가 난 것으로 만들고 판다
        signals.deleteAll()
        signals.save(waiting(GOLD, Decision.SELL, TRADE_DATE))
        at(10, 0, day = 1)
        scheduler.trade()
        at(10, 1, day = 1)
        scheduler.trade()
        val sell = orders.findAll().single { it.side == Side.SELL }
        assertEquals(OrderStatus.FILLED, sell.status)
        assertEquals(OrderType.MARKET, sell.orderType)
        assertEquals(buy.qty, sell.qty)
        assertEquals("3", fake.orderCalls().last().body!!["trde_tp"].asText())
        assertFalse(fake.calls.any { it.server == "kiwoom" }, "모의투자는 실거래 서버를 부르지 않는다")
    }

    private fun waiting(code: String, decision: Decision, base: java.time.LocalDate) = TradeSignal(
        accountId = accountId, baseDate = base, stockCode = code, stockName = code, fromAccount = true, rankNo = null, tradeValue = null, decision = decision, reason = "테스트 신호",
        closePrice = null, shortValue = null, longValue = null, rsi = null, status = SignalStatus.WAITING, createdAt = clock.now, updatedAt = clock.now,
    )

    // ---------- 모드 ----------

    @Test
    fun `꺼짐과 정지에서는 아무 주문도 만들지 않는다`() {
        goldenSignal(TradeMode.OFF)
        executor.run(accountId)
        mode(TradeMode.MOCK) { stopped = true }
        executor.run(accountId)
        assertEquals(0, orders.count())
        assertEquals(0, fake.orderCalls().size)
    }

    @Test
    fun `모의 실행은 기록만 하고 키움에 주문하지 않는다`() {
        goldenSignal(TradeMode.DRY_RUN)
        executor.run(accountId)
        executor.run(accountId)
        assertEquals(OrderStatus.FILLED, order().status)
        assertEquals(TradeMode.DRY_RUN, order().mode)
        assertContains(codes(), "SIMULATED")
        assertEquals(0, fake.orderCalls().size)
    }

    @Test
    fun `서버가 허용하지 않으면 DB에 실거래로 저장되어 있어도 보내지 않는다`() {
        goldenSignal(TradeMode.LIVE)
        account.isVirtual = "N"
        accountRepository.save(account)
        executor.run(accountId)
        assertEquals(0, orders.count())
        assertEquals(0, fake.orderCalls().size)
        assertContains(codes(), "LIVE_DISABLED")

        val (status, body) = call("POST", "/api/v1/trade/accounts/$accountId/mode", login(), mapOf("mode" to "LIVE", "confirmAccountNum" to account.accountNum))
        assertEquals(400, status, body.toString())
    }

    @Autowired lateinit var accountRepository: com.ats.server.domain.account.repository.MemberAccountRepository

    @Test
    fun `주문을 저장한 뒤 보내기 전에 정지해도 보내지 않는다`() {
        goldenSignal()
        // 주문이 저장되는 순간(커밋 전) 정지 요청이 들어와 잠금을 기다리다가, 커밋되자마자 정지한다.
        jdbc.execute("create trigger if not exists stop_after_order after insert on trade_order for each row call \"${StopOnInsert::class.java.name}\"")
        try {
            executor.run(accountId)
        } finally {
            jdbc.execute("drop trigger stop_after_order")
        }
        assertEquals(OrderStatus.NOT_SENT, order().status, order().message)
        assertEquals(0, fake.orderCalls().size)
    }

    /** 주문을 저장하는 같은 트랜잭션에서 정지를 켠다. 검사는 이미 끝난 뒤다. */
    class StopOnInsert : org.h2.api.Trigger {
        override fun fire(conn: java.sql.Connection, oldRow: Array<out Any?>?, newRow: Array<out Any?>?) {
            conn.createStatement().use { it.executeUpdate("update trade_setting set stopped = true") }
        }
    }

    // ---------- 응답 처리와 중복 방지 ----------

    @Test
    fun `응답을 못 받으면 확인 필요로 두고, 다시 보내지 않고 조회로 맞춘다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.ACCEPT_BUT_HANG
        executor.run(accountId)
        assertEquals(OrderStatus.UNKNOWN, order().status)

        fake.behavior = OrderBehavior.FILL
        at(10, 1)
        executor.run(accountId)
        assertEquals(OrderStatus.FILLED, order().status)
        assertNotNull(order().brokerOrderNo)
        assertEquals(1, fake.orderCalls().size)
    }

    @Test
    fun `503을 받아도 자동으로 다시 보내지 않는다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.ACCEPT_BUT_503
        executor.run(accountId)
        assertEquals(OrderStatus.UNKNOWN, order().status)
        assertEquals(1, fake.orderCalls().size)
    }

    @Test
    fun `접수되지 않은 확인 필요 주문은 사용자가 정리할 때까지 남는다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.HANG_WITHOUT_ACCEPT
        executor.run(accountId)
        fake.behavior = OrderBehavior.FILL
        repeat(3) { at(10, 1 + it); executor.run(accountId) }
        assertEquals(OrderStatus.UNKNOWN, order().status)
        assertEquals(1, fake.orderCalls().size)

        val token = login()
        assertEquals(200, call("POST", "/api/v1/trade/accounts/$accountId/orders/${order().id}/not-placed", token).first)
        assertEquals(OrderStatus.NOT_SENT, order().status)
        executor.run(accountId)
        assertEquals(1, fake.orderCalls().size, "정리한 뒤에도 같은 신호로 다시 보내지 않는다")
    }

    @Test
    fun `거부와 요청 초과는 이유를 남기고 다시 보내지 않는다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.REJECT
        executor.run(accountId)
        executor.run(accountId)
        assertEquals(OrderStatus.REJECTED, order().status)
        assertContains(order().message!!, "증거금이 부족")
        assertEquals(1, fake.orderCalls().size)
    }

    @Test
    fun `보내는 도중 서버가 꺼졌다 켜져도 다시 보내지 않는다`() {
        val signal = goldenSignal()
        executor.run(accountId)
        val saved = order()
        // 저장만 되고 결과를 기록하지 못한 상태, 신호까지 대기로 돌아간 최악의 경우
        saved.status = OrderStatus.SENDING; saved.brokerOrderNo = null
        orders.save(saved)
        fake.orders.clear()
        val again = signals.findById(signal.id!!).get()
        again.status = SignalStatus.WAITING
        signals.save(again)

        at(10, 2)
        executor.run(accountId)
        assertEquals(OrderStatus.UNKNOWN, order().status)
        assertEquals(1, fake.orderCalls().size)

        // 주문이 끝난 것으로 정리되어도 유일 키가 막는다
        val finished = order()
        finished.status = OrderStatus.NOT_SENT
        orders.save(finished)
        executor.run(accountId)
        assertEquals(1, fake.orderCalls().size)
        assertContains(codes(), "DUPLICATE")
    }

    @Test
    fun `동시에 실행해도 한 번만 주문한다`() {
        goldenSignal()
        val start = CountDownLatch(1)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        (1..6).map { thread { start.await(); runCatching { executor.run(accountId) }.onFailure(errors::add) } }.also { start.countDown() }.forEach { it.join() }
        assertEquals(emptyList(), errors.toList())
        assertEquals(1, orders.count())
        assertEquals(1, fake.orderCalls().size)
    }

    @Test
    fun `같은 키움 계좌를 두 번 등록해도 한 번만 주문한다`() {
        goldenSignal()
        val second = fixture.account(account.member, number = "50000001") // 표기만 다른 같은 번호
        settings.save(TradeSetting(second.memberAccountId!!, TradeMode.MOCK, updatedAt = clock.now))
        signalService.analyze(second.memberAccountId!!)
        executor.run(accountId)
        executor.run(second.memberAccountId!!)
        assertEquals(1, fake.orderCalls().size)
    }

    @Test
    fun `토큰이 거부되면 조회는 새 토큰으로 다시 한다`() {
        goldenSignal()
        executor.run(accountId)
        fake.rejectNextToken = true
        assertNotNull(broker.sync(accountId))
        assertEquals(2, fake.calls.count { it.api == "token" })
    }

    // ---------- 주문을 막는 조건 ----------

    @Test
    fun `오래된 시세, 장 시간 밖, 휴장일에는 주문하지 않는다`() {
        goldenSignal()
        fake.quoteAgeSeconds = 120
        executor.run(accountId)
        assertContains(codes(), "STALE_QUOTE")
        fake.quoteAgeSeconds = 1
        at(9, 2)
        executor.run(accountId)
        assertContains(codes(), "MARKET_CLOSED")
        assertEquals(0, orders.count())
    }

    @Test
    fun `휴장일이면 다음 개장일로 미룬다`() {
        goldenSignal()
        days.save(MarketDay(TRADE_DATE, false, fetchedAt = clock.now))
        executor.run(accountId)
        assertEquals(0, orders.count())
        at(10, 0, day = 1)
        executor.run(accountId)
        assertEquals(1, orders.count())
    }

    @Autowired lateinit var days: com.ats.server.domain.trade.repository.MarketDayRepository

    @Test
    fun `거래일이 지난 신호는 쓰지 않는다`() {
        val signal = goldenSignal()
        at(10, 0, day = 1)
        executor.run(accountId)
        assertEquals(0, orders.count())
        assertEquals(SignalStatus.EXPIRED, signals.findById(signal.id!!).get().status)
    }

    @Test
    fun `키움 잔고를 못 읽으면 주문하지 않고 이유를 남긴다`() {
        goldenSignal()
        executor.run(accountId)
        orders.deleteAll(); fake.calls.clear()
        val signal = signals.findAll().single { it.stockCode == GOLD }
        signal.status = SignalStatus.WAITING
        signals.save(signal)
        fake.kiwoomReadFails = true
        executor.run(accountId)
        assertEquals(0, fake.orderCalls().size)
        assertContains(codes(), "BALANCE_UNKNOWN")
        val balance = balances.findById(accountId).get()
        assertNotNull(balance.syncedAt, "마지막으로 성공한 잔고는 남는다")
        assertContains(balance.errorMessage!!, "거절")
    }

    @Test
    fun `자동매매가 사지 않은 보유 종목은 팔지 않고, 전체 보유로 바꾸면 판다`() {
        fixture.stock(DEAD, "데드물산", TradeFixture.dead(), 1_000_000)
        fake.holdings[DEAD] = Holding(7, "데드물산", 15_000)
        mode(TradeMode.MOCK)
        broker.sync(accountId)
        signalService.analyze(accountId)
        val signal = signals.findAll().single()
        assertEquals(Decision.SELL, signal.decision, signal.reason)
        assertTrue(signal.fromAccount)
        executor.run(accountId)
        assertEquals(0, fake.orderCalls().size)
        assertContains(codes(), "NOTHING_TO_SELL")

        mode(TradeMode.MOCK) { sellScope = SellScope.ALL }
        executor.run(accountId)
        assertEquals("7", fake.orderCalls().single().body!!["ord_qty"].asText())
        assertEquals("kt10001", fake.orderCalls().single().api)
    }

    @Test
    fun `손실 한도에 닿으면 그날은 값이 돌아와도 사지 않는다`() {
        goldenSignal(TradeMode.DRY_RUN)
        orders.save(
            TradeOrder(
                accountId = accountId, mode = TradeMode.DRY_RUN, signalId = 0, idempotencyKey = "old", stockCode = FLAT, stockName = "보합상사", side = Side.BUY, orderType = OrderType.LIMIT,
                qty = 40, price = 10_000.toBigDecimal(), reason = "", status = OrderStatus.FILLED, orderDate = BASE_DATE, requestedAt = clock.now, filledQty = 40, filledPrice = 10_000.toBigDecimal(), updatedAt = clock.now,
            )
        )
        fake.prices[FLAT] = 7_500 // 40주 x -2,500 = -100,000
        executor.run(accountId)
        assertContains(codes(), "LOSS_LIMIT")
        fake.prices[FLAT] = 10_000
        executor.run(accountId)
        assertEquals(1, orders.count())
        assertEquals(TRADE_DATE, settings.findById(accountId).get().lossHaltDate)
    }

    @Test
    fun `접수된 주문을 취소하면 다음 조회에서 취소로 바뀐다`() {
        goldenSignal()
        fake.behavior = OrderBehavior.KEEP_OPEN
        executor.run(accountId)
        val token = login()
        val (status, body) = call("POST", "/api/v1/trade/accounts/$accountId/orders/${order().id}/cancel", token)
        assertEquals(200, status, body.toString())
        assertEquals(OrderStatus.CANCELED, order().status)
        assertEquals("kt10003", fake.orderCalls().last().api)
    }

    // ---------- 분석 ----------

    @Test
    fun `거래대금 상위 50종목과 내 종목만 분석한다`() {
        repeat(55) { fixture.stock("8%05d".format(it), "종목$it", TradeFixture.flat(1_000L + it), 100_000) }
        fixture.stock("700001", "직접 산 ETF", TradeFixture.golden(), 90_000_000, master = false)
        fixture.stock("700002", "남의 ETF", TradeFixture.golden(), 90_000_000, master = false)
        fake.holdings["700001"] = Holding(1, "직접 산 ETF", 10_000)
        fake.holdings["800000"] = Holding(1, "종목0", 1_000)
        mode(TradeMode.MOCK)
        broker.sync(accountId)
        signalService.analyze(accountId)
        val rows = signals.findAll()
        assertEquals(52, rows.size)
        assertEquals((1..50).toList(), rows.mapNotNull { it.rankNo }.sorted())
        assertEquals("800054", rows.single { it.rankNo == 1 }.stockCode)
        assertFalse(rows.any { it.stockCode == "700002" })
        val etf = rows.single { it.stockCode == "700001" }
        assertEquals(Decision.NONE, etf.decision)
        assertContains(etf.reason, "ETF")
        assertNull(rows.single { it.stockCode == "800000" }.rankNo)
    }

    @Test
    fun `장중에는 오늘 일봉을 쓰지 않는다`() {
        goldenSignal()
        jdbc.update("update stock_daily set base_date = ? where base_date = ? and stock_code = ?", TRADE_DATE, BASE_DATE, GOLD)
        at(15, 59)
        assertEquals(BASE_DATE, signalService.latestCompletedDate())
        at(16, 0)
        assertEquals(TRADE_DATE, signalService.latestCompletedDate())
    }

    @Autowired lateinit var jdbc: org.springframework.jdbc.core.JdbcTemplate

    @Test
    fun `수정주가에 빠진 날이 있거나 받지 못하면 제외한다`() {
        goldenSignal()
        // 상위 종목이 셋 이상이어야 공통 거래일을 정할 수 있다
        repeat(3) { fixture.stock("80000$it", "종목$it", TradeFixture.flat(), 1_000) }
        val days = TradeFixture.tradingDays(60)
        fake.adjustedBars[GOLD] = days.zip(TradeFixture.golden()).filter { it.first != days[40] }
        signalService.analyze(accountId)
        fun gold() = signals.findAll().single { it.stockCode == GOLD }
        assertEquals(Decision.EXCLUDED, gold().decision)
        fake.adjustedBars.remove(GOLD)
        signalService.analyze(accountId)
        assertEquals(Decision.EXCLUDED, gold().decision)
        fake.adjustedBars[GOLD] = days.zip(TradeFixture.golden())
        signalService.analyze(accountId)
        assertEquals(Decision.BUY, gold().decision, gold().reason)
    }

    @Test
    fun `수집이 덜 끝난 날은 분석하지 않는다`() {
        goldenSignal()
        jdbc.update("delete from stock_daily where base_date = ? and stock_code = ?", BASE_DATE, FLAT)
        assertThrows<com.ats.server.global.error.BadRequestException> { signalService.analyze(accountId) }
    }

    // ---------- 권한 ----------

    @Test
    fun `로그인한 본인 계좌만 볼 수 있다`() {
        goldenSignal()
        executor.run(accountId)
        fixture.member("other@test.dev")
        val other = login("other@test.dev")
        val mine = login()
        val base = "/api/v1/trade/accounts/$accountId"
        val range = "from=2026-06-01&to=2026-06-10"
        val setting = json.convertValue(call("GET", base, mine).second["setting"], Map::class.java)
        val requests = listOf(
            Triple("GET", base, null), Triple("GET", "$base/signals", null), Triple("GET", "$base/history?$range", null), Triple("GET", "$base/logs", null),
            Triple("GET", "$base/chart/$GOLD?$range", null), Triple("PUT", "$base/setting", setting), Triple("POST", "$base/mode", mapOf("mode" to "OFF")),
            Triple("POST", "$base/resume", mapOf("confirmAccountNum" to null)), Triple("POST", "$base/sync", null), Triple("POST", "$base/analyze", null), Triple("POST", "$base/stop", null),
        )
        for ((method, path, body) in requests) {
            assertEquals(401, call(method, path, null, body).first, "$method $path 로그인 없음")
            assertEquals(404, call(method, path, other, body).first, "$method $path 남의 계좌")
            val (status, answer) = call(method, path, mine, body)
            assertEquals(200, status, "$method $path 본인: $answer")
        }
        val order = "$base/orders/${order().id}"
        listOf("$order/cancel", "$order/not-placed", "$base/positions/$GOLD/release").forEach { assertEquals(404, call("POST", it, other).first) }
        assertEquals(404, call("POST", "$order/link", other, mapOf("orderNo" to "1")).first)
        assertEquals(404, call("GET", "$order/candidates", other).first)
        assertTrue(settings.findById(accountId).get().stopped)
    }

    @Test
    fun `처음 연 계좌는 꺼짐이고, 잘못된 설정은 저장하지 않는다`() {
        val token = login()
        val base = "/api/v1/trade/accounts/$accountId"
        val first = call("GET", base, token).second
        assertEquals("OFF", first["mode"].asText())
        assertTrue(first["balance"].isNull, "가져온 적 없는 잔고를 0으로 보여주지 않는다")
        @Suppress("UNCHECKED_CAST")
        val setting = json.convertValue(first["setting"], Map::class.java) as Map<String, Any>
        assertEquals(400, call("PUT", "$base/setting", token, setting + ("shortPeriod" to 20)).first)
        assertEquals(400, call("PUT", "$base/setting", token, setting + ("perOrderAmount" to 0)).first)
        assertEquals(400, call("PUT", "$base/setting", token, setting + ("sellScope" to "NOPE")).first)
        assertEquals(5, settings.findById(accountId).get().shortPeriod)
        assertEquals(200, call("PUT", "$base/setting", token, setting + ("shortPeriod" to 10)).first)
        assertEquals(10, settings.findById(accountId).get().shortPeriod)
    }

    @Test
    fun `키를 바꾸면 자동매매가 꺼지고 예전 토큰과 잔고를 버린다`() {
        goldenSignal()
        executor.run(accountId)
        broker.sync(accountId)
        val token = login()
        assertEquals(200, call("PUT", "/api/v1/accounts/$accountId", token, mapOf("apiKey" to "changed-key")).first)
        assertEquals(TradeMode.OFF, settings.findById(accountId).get().mode)
        assertNull(balances.findById(accountId).orElse(null)?.syncedAt)
        assertEquals(1, fake.calls.count { it.api == "revoke" })
        fake.calls.clear()
        broker.sync(accountId)
        assertTrue(fake.calls.filter { it.api.startsWith("kt") }.all { it.auth!!.endsWith("changed-key") })
    }
}
