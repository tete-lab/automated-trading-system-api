package com.ats.server.trade

import com.ats.server.domain.trade.entity.OrderType
import com.ats.server.domain.trade.entity.Side
import com.ats.server.infra.kiwoom.client.KiwoomSession
import com.ats.server.infra.kiwoom.client.KiwoomTradeClient
import com.ats.server.infra.kiwoom.client.SendResult
import com.ats.server.support.FakeBrokers
import com.ats.server.support.MutableClock
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertIs

class KiwoomSendTest {
    @Test
    fun `호출 간격을 기다리는 동안 정지하면 보내지 않는다`() = FakeBrokers(MutableClock(LocalDateTime.of(2026, 6, 10, 10, 0))).use { fake ->
        val client = KiwoomTradeClient(ObjectMapper(), "${fake.url}/kiwoom", "${fake.url}/kiwoom-mock", intervalMs = 600, timeoutMs = 2_000)
        val session = KiwoomSession(1, true, "token")
        var stopped = false
        fun buy() = client.order(session, Side.BUY, "900010", 1, 1_000.toBigDecimal(), OrderType.LIMIT) { if (stopped) "즉시 정지 상태입니다." else null }
        assertIs<SendResult.Accepted>(buy())
        val stop = thread { Thread.sleep(200); stopped = true }
        assertEquals(SendResult.NotSent("즉시 정지 상태입니다."), buy())
        stop.join()
        assertEquals(1, fake.orderCalls().size)
    }
}
