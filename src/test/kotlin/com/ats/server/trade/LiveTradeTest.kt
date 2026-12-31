package com.ats.server.trade

import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.TradeMode
import org.junit.jupiter.api.Test
import org.springframework.test.context.TestPropertySource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 서버에서 실거래를 허용한 경우. 여기서도 상대는 가짜 서버다. */
@TestPropertySource(properties = ["ats.autotrade.live-enabled=true"])
class LiveTradeTest : TradeTestBase() {
    override val virtual = false
    private val base get() = "/api/v1/trade/accounts/$accountId"

    @Test
    fun `계좌번호를 정확히 입력해야 실거래가 켜진다`() {
        goldenSignal(TradeMode.OFF)
        val token = login()
        assertEquals(400, call("POST", "$base/mode", token, mapOf("mode" to "LIVE")).first)
        assertEquals(400, call("POST", "$base/mode", token, mapOf("mode" to "LIVE", "confirmAccountNum" to "5000-0002")).first)
        assertEquals(TradeMode.OFF, settings.findById(accountId).get().mode)
        executor.run(accountId)
        assertEquals(0, fake.orderCalls().size)

        assertEquals(200, call("POST", "$base/mode", token, mapOf("mode" to "LIVE", "confirmAccountNum" to "5000-0001")).first)
        executor.run(accountId)
        assertEquals("kiwoom", fake.orderCalls().single().server)
        assertEquals(OrderStatus.ACCEPTED, order().status)
        assertTrue(fake.calls.none { it.server == "kiwoom-mock" })
    }

    @Test
    fun `정지하면 확인이 풀려 다시 확인해야 한다`() {
        goldenSignal(TradeMode.LIVE)
        val token = login()
        assertEquals(200, call("POST", "$base/stop", token).first)
        executor.run(accountId)
        assertEquals(400, call("POST", "$base/resume", token, mapOf("confirmAccountNum" to "")).first)
        assertNull(settings.findById(accountId).get().liveConfirmedAt)
        executor.run(accountId)
        assertEquals(0, fake.orderCalls().size)
        assertEquals(200, call("POST", "$base/resume", token, mapOf("confirmAccountNum" to "5000-0001")).first)
        assertNotNull(settings.findById(accountId).get().liveConfirmedAt)
        executor.run(accountId)
        assertEquals(1, fake.orderCalls().size)
    }

    @Test
    fun `실거래 계좌로는 모의투자 모드를 켤 수 없다`() {
        assertEquals(400, call("POST", "$base/mode", login(), mapOf("mode" to "MOCK")).first)
    }
}
