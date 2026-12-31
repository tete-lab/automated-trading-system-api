package com.ats.server.domain.trade.rule

import com.ats.server.domain.stock.service.TechnicalIndicators
import com.ats.server.domain.trade.entity.Combine
import com.ats.server.domain.trade.entity.CrossBasis
import com.ats.server.domain.trade.entity.Decision
import com.ats.server.domain.trade.entity.TradeSetting
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/** 장이 끝나 확정된 일봉 */
data class Bar(val date: LocalDate, val close: Double, val volume: Long)

data class SignalConfig(
    val crossBasis: CrossBasis,
    val shortPeriod: Int,
    val longPeriod: Int,
    val rsiPeriod: Int,
    val buyRsi: Int,
    val sellRsi: Int,
    val buyCombine: Combine,
    val sellCombine: Combine,
) {
    /** 어제와 오늘 값을 비교하므로 가장 긴 기간보다 하루 더 필요하다. */
    val requiredBars: Int
        get() = maxOf(if (crossBasis == CrossBasis.SMA) longPeriod + 1 else MACD_BARS, rsiPeriod + 2)

    companion object {
        private const val MACD_BARS = 35 // 26일 EMA에 시그널 9일

        fun of(setting: TradeSetting, buyRsi: Int, sellRsi: Int) = SignalConfig(
            setting.crossBasis, setting.shortPeriod, setting.longPeriod, setting.rsiPeriod,
            buyRsi, sellRsi, setting.buyCombine, setting.sellCombine,
        )
    }
}

data class SignalResult(
    val decision: Decision,
    val reason: String,
    val close: BigDecimal? = null,
    val short: BigDecimal? = null,
    val long: BigDecimal? = null,
    val rsi: BigDecimal? = null,
)

/**
 * 확정된 일봉으로만 판단한다. bars의 마지막이 기준일이고, 그 뒤의 데이터는 받지 않는다.
 *
 * - 골든크로스: 단기선이 장기선 아래에 있다가 기준일에 위로 올라감. 데드크로스는 반대.
 * - 과매도: RSI가 기준값 이하. OR일 때는 기준일에 새로 들어온 날만 신호로 본다.
 *   (과매도가 이어지는 동안 매일 사는 것을 막는다)
 * - AND: 기준일에 크로스가 나고 RSI도 기준 안에 있어야 한다.
 */
object SignalRule {

    fun evaluate(bars: List<Bar>, config: SignalConfig): SignalResult {
        if (bars.size < config.requiredBars) {
            return excluded("시세가 ${bars.size}일치뿐이라 계산할 수 없습니다. (${config.requiredBars}일 필요)")
        }
        val closes = bars.map { it.close }
        val before = closes.dropLast(1)
        val (shortSeries, longSeries) = lines(closes, config)
        val cross = cross(shortSeries.zip(longSeries) { s, l -> s - l })
        val rsi = TechnicalIndicators.rsi(closes, config.rsiPeriod)!!
        val previousRsi = TechnicalIndicators.rsi(before, config.rsiPeriod)!!

        val oversold = rsi <= config.buyRsi
        val overbought = rsi >= config.sellRsi
        val buy = when (config.buyCombine) {
            Combine.OR -> cross > 0 || (oversold && previousRsi > config.buyRsi)
            Combine.AND -> cross > 0 && oversold
        }
        val sell = when (config.sellCombine) {
            Combine.OR -> cross < 0 || (overbought && previousRsi < config.sellRsi)
            Combine.AND -> cross < 0 && overbought
        }

        val facts = describe(config, cross, shortSeries.last(), longSeries.last(), rsi, previousRsi)
        val decision = when {
            buy && sell -> Decision.CONFLICT
            buy -> Decision.BUY
            sell -> Decision.SELL
            else -> Decision.NONE
        }
        val prefix = when (decision) {
            Decision.CONFLICT -> "매수와 매도 신호가 같이 나와 주문하지 않습니다. "
            Decision.NONE -> "신호 없음. "
            else -> ""
        }
        return SignalResult(decision, prefix + facts, money(closes.last()), money(shortSeries.last()), money(longSeries.last()), money(rsi))
    }

    fun excluded(reason: String) = SignalResult(Decision.EXCLUDED, reason)

    private fun lines(closes: List<Double>, config: SignalConfig): Pair<List<Double>, List<Double>> = when (config.crossBasis) {
        CrossBasis.SMA -> {
            // 두 선을 같은 날짜끼리 비교하도록 장기선이 있는 날부터 자른다.
            fun series(period: Int) = (config.longPeriod..closes.size).map { closes.subList(it - period, it).average() }
            series(config.shortPeriod) to series(config.longPeriod)
        }
        CrossBasis.MACD -> {
            val macd = TechnicalIndicators.emaSeries(closes, 12).zip(TechnicalIndicators.emaSeries(closes, 26)) { a, b -> a - b }
            macd to TechnicalIndicators.emaSeries(macd, 9)
        }
    }

    /** 1: 골든, -1: 데드, 0: 없음. 두 선이 같았던 날은 건너뛰고 그 전 상태와 비교한다. */
    private fun cross(diffs: List<Double>): Int {
        val today = sign(diffs.last())
        val previous = diffs.dropLast(1).map(::sign).lastOrNull { it != 0 } ?: 0
        return if (today != 0 && previous == -today) today else 0
    }

    // 평균 계산의 소수점 오차를 교차로 보지 않는다.
    private fun sign(value: Double) = if (value > EPSILON) 1 else if (value < -EPSILON) -1 else 0

    private fun describe(config: SignalConfig, cross: Int, short: Double, long: Double, rsi: Double, previousRsi: Double): String {
        val names = when (config.crossBasis) {
            CrossBasis.SMA -> "${config.shortPeriod}일선" to "${config.longPeriod}일선"
            CrossBasis.MACD -> "MACD" to "시그널"
        }
        val crossText = when (cross) {
            1 -> "골든크로스"
            -1 -> "데드크로스"
            else -> "크로스 없음"
        } + " (${names.first} ${money(short)}, ${names.second} ${money(long)})"
        val rsiText = "RSI(${config.rsiPeriod}일 단순평균) ${money(rsi)}, 전날 ${money(previousRsi)}" + when {
            rsi <= config.buyRsi -> " · 과매도 (${config.buyRsi} 이하)"
            rsi >= config.sellRsi -> " · 과매수 (${config.sellRsi} 이상)"
            else -> ""
        }
        return "$crossText. $rsiText"
    }

    private fun money(value: Double) = BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP)

    private const val EPSILON = 1e-9
}
