package com.ats.server.trade

import com.ats.server.domain.trade.entity.Combine
import com.ats.server.domain.trade.entity.CrossBasis
import com.ats.server.domain.trade.entity.Decision
import com.ats.server.domain.trade.rule.Bar
import com.ats.server.domain.trade.rule.SignalConfig
import com.ats.server.domain.trade.rule.SignalRule
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertContains
import kotlin.test.assertEquals

class SignalRuleTest {
    private val config = SignalConfig(CrossBasis.SMA, 2, 4, 3, buyRsi = 30, sellRsi = 70, Combine.OR, Combine.OR)

    /** 크로스만 보려고 RSI가 절대 닿지 않게 한 설정 */
    private val crossOnly = config.copy(buyRsi = -1, sellRsi = 101)
    /** RSI만 보려고 크로스가 거의 없게 한 하락 흐름에서 쓴다 */
    private fun bars(vararg closes: Number) = closes.mapIndexed { i, c -> Bar(LocalDate.of(2026, 1, 1).plusDays(i.toLong()), c.toDouble(), 100) }
    private fun decide(config: SignalConfig, vararg closes: Number) = SignalRule.evaluate(bars(*closes), config).decision

    @Test
    fun `단기선이 장기선을 넘은 날만 골든크로스다`() {
        // 2일 평균과 4일 평균. 마지막 날 (90+120)/2=105 > (100+95+90+120)/4=101.25, 전날 92.5 < 96.25
        assertEquals(Decision.BUY, decide(crossOnly, 100, 100, 95, 90, 120))
        assertEquals(Decision.NONE, decide(crossOnly, 100, 100, 95, 90, 120, 125), "넘은 다음 날은 신호가 아니다")
        assertEquals(Decision.SELL, decide(crossOnly, 100, 100, 105, 110, 80))
        assertEquals(Decision.NONE, decide(crossOnly, 100, 100, 105, 110, 80, 75))
    }

    @Test
    fun `두 선이 만났다가 원래 방향으로 돌아가면 크로스가 아니다`() {
        // 위에 있다가 같아진 뒤 다시 위: 마지막 날 골든이 아니어야 한다
        val touch = arrayOf<Number>(100, 100, 110, 110, 100, 120) // 전날 2일=105, 4일=105
        assertEquals(Decision.NONE, decide(crossOnly, *touch))
        // 처음부터 계속 같다가 벌어지면 방향이 바뀐 것이 아니다
        assertEquals(Decision.NONE, decide(crossOnly, 100, 100, 100, 100, 100, 120))
        // 아래에 있다가 같아진 뒤 위로 가면 골든크로스다
        assertEquals(Decision.BUY, decide(crossOnly, 100, 100, 90, 90, 100, 120))
    }

    @Test
    fun `RSI 경계값은 포함한다`() {
        // 등락 +3, -7, 0 → 상승평균 1, 하락평균 7/3, RSI = 30
        val closes = arrayOf<Number>(100, 100, 100, 100, 103, 96, 96)
        val result = SignalRule.evaluate(bars(*closes), config)
        assertEquals("30.00", result.rsi!!.toPlainString())
        assertContains(result.reason, "과매도 (30 이하)")
        assertEquals(false, "과매도" in SignalRule.evaluate(bars(*closes), config.copy(buyRsi = 29)).reason)
        // 등락 -3, +7, 0 → RSI = 70
        assertContains(SignalRule.evaluate(bars(100, 100, 100, 100, 97, 104, 104), config).reason, "과매수 (70 이상)")
    }

    @Test
    fun `과매도가 이어지면 처음 들어온 날만 신호다`() {
        val flatCross = config.copy(shortPeriod = 2, longPeriod = 4)
        val entry = SignalRule.evaluate(bars(100, 103, 101, 104, 90), flatCross.copy(sellCombine = Combine.AND))
        assertEquals(Decision.BUY, entry.decision)
        val next = SignalRule.evaluate(bars(100, 103, 101, 104, 90, 85, 80), flatCross.copy(sellCombine = Combine.AND))
        assertContains(next.reason, "과매도")
        assertEquals(Decision.NONE, next.decision)
    }

    @Test
    fun `AND는 크로스와 RSI가 모두 맞아야 한다`() {
        val golden = arrayOf<Number>(100, 100, 95, 90, 120)
        assertEquals(Decision.NONE, decide(config.copy(buyCombine = Combine.AND, sellCombine = Combine.AND), *golden))
        // 과매도 기준을 높이면 같은 날 둘 다 맞는다
        assertEquals(Decision.BUY, decide(config.copy(buyCombine = Combine.AND, sellCombine = Combine.AND, buyRsi = 90, sellRsi = 99), *golden))
    }

    @Test
    fun `매수와 매도가 같이 나오면 주문하지 않는다`() {
        // 급등으로 골든크로스와 과매수 진입이 같은 날 나온다
        val result = SignalRule.evaluate(bars(100, 100, 95, 90, 120), config)
        assertEquals(Decision.CONFLICT, result.decision)
        assertContains(result.reason, "골든크로스")
        assertContains(result.reason, "과매수")
    }

    @Test
    fun `시세가 모자라면 판단하지 않는다`() {
        assertEquals(Decision.EXCLUDED, decide(crossOnly, 100, 95, 90, 120))
    }

    @Test
    fun `MACD 기준은 추천 메일의 계산과 같은 날 크로스를 낸다`() {
        val closes = (0 until 60).map { 100 + 10 * kotlin.math.sin(it / 5.0) }
        val macd = crossOnly.copy(crossBasis = CrossBasis.MACD)
        for (size in 35..60) {
            val part = closes.take(size)
            val expected = when (com.ats.server.domain.stock.service.TechnicalIndicators.macd(part).third) { 1 -> Decision.BUY; -1 -> Decision.SELL; else -> Decision.NONE }
            assertEquals(expected, SignalRule.evaluate(part.mapIndexed { i, c -> Bar(LocalDate.of(2026, 1, 1).plusDays(i.toLong()), c, 1) }, macd).decision, "$size 일째")
        }
    }
}
