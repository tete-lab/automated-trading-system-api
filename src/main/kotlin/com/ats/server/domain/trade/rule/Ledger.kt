package com.ats.server.domain.trade.rule

import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.Side
import com.ats.server.domain.trade.entity.TradeOrder
import com.ats.server.domain.trade.entity.TradePositionStop
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime

/** 자동매매가 산 수량. cost는 남은 수량의 매입금액이다. (수수료 제외) */
data class Position(val stockCode: String, val stockName: String, val qty: Long, val cost: BigDecimal)

/** 사용자가 키움에서 직접 판 것 */
data class ManualSell(val stockCode: String, val qty: Long, val price: BigDecimal, val at: LocalDateTime)

/**
 * 자동매매 주문 기록으로 계산한 상태.
 *
 * - 직접 판 수량은 자동매매분부터 판 것으로 보고 줄인다. 덜 파는 쪽이라 사용자가 산 주식을 자동으로 파는 일이 없다.
 * - 사용자가 자동매매에서 제외한 종목은 그 시각에 자동매매분이 0이 된다.
 */
class Ledger(
    private val orders: List<TradeOrder>,
    private val today: LocalDate,
    private val costs: TradeCosts = TradeCosts.NONE,
    manualSells: List<ManualSell> = emptyList(),
    stops: List<TradePositionStop> = emptyList(),
    /** 사용자가 자동매매에서 제외하고 다시 허용하지 않은 종목. 매도 대상이 전체 보유여도 자동매매가 새로 산 수량만 판다. */
    val excluded: Set<String> = emptySet(),
) {
    private sealed interface Event { val at: LocalDateTime }
    private class Trade(val order: TradeOrder) : Event {
        override val at: LocalDateTime = order.orderDate.atTime(order.requestedAt.toLocalTime())
    }
    private class Manual(val sell: ManualSell) : Event { override val at = sell.at }
    private class Release(override val at: LocalDateTime) : Event

    /** 종목 하나의 오늘 움직임 */
    private class Day(val startQty: Long, val endQty: Long, val releasedQty: Long, val cash: BigDecimal)

    val positions: Map<String, Position>
    /** 오늘 판 자동매매분의 손익. 매입가 기준이고 수수료와 세금을 뺐다. */
    val realizedToday: BigDecimal
    private val days = mutableMapOf<String, Day>()
    private val beyond = mutableMapOf<String, Long>()

    init {
        var realized = BigDecimal.ZERO
        val manual = manualSells.groupBy { it.stockCode }
        val released = stops.filter { it.releasedAt != null }.groupBy { it.stockCode }
        positions = orders.filter { it.filledQty > 0 }.groupBy { it.stockCode }.mapNotNull { (code, trades) ->
            var qty = 0L
            var cost = BigDecimal.ZERO
            var startQty: Long? = null
            var releasedQty = 0L
            var cash = BigDecimal.ZERO

            fun sell(sold: Long, price: BigDecimal, isToday: Boolean) {
                if (sold == 0L) return
                val soldCost = cost * sold.toBigDecimal().divide(qty.toBigDecimal(), 10, RoundingMode.HALF_UP)
                if (isToday) {
                    val received = costs.received(price * sold.toBigDecimal())
                    cash += received
                    realized += received - costs.paid(soldCost)
                }
                qty -= sold
                cost -= soldCost
            }

            val events = trades.map(::Trade) + manual[code].orEmpty().map(::Manual) + released[code].orEmpty().map { Release(it.releasedAt!!) }
            for (event in events.sortedBy { it.at }) {
                val isToday = event.at.toLocalDate() == today
                if (isToday && startQty == null) startQty = qty
                when (event) {
                    is Trade -> {
                        val order = event.order
                        if (order.side == Side.BUY) {
                            val amount = order.filledPrice * order.filledQty.toBigDecimal()
                            qty += order.filledQty
                            cost += amount
                            if (isToday) cash -= costs.paid(amount)
                        } else {
                            // ALL 설정에서는 원래 보유분까지 팔아 장부보다 많이 팔 수 있다. 장부에는 자동매매분만 반영한다.
                            val sold = minOf(qty, order.filledQty)
                            if (order.filledQty > sold) beyond.merge(code, order.filledQty - sold, Long::plus)
                            sell(sold, order.filledPrice, isToday)
                        }
                    }
                    is Manual -> sell(minOf(qty, event.sell.qty), event.sell.price, isToday)
                    is Release -> {
                        if (isToday) releasedQty += qty
                        qty = 0
                        cost = BigDecimal.ZERO
                    }
                }
            }
            days[code] = Day(startQty ?: qty, qty, releasedQty, cash)
            if (qty == 0L) null else code to Position(code, trades.last().stockName, qty, cost.setScale(2, RoundingMode.HALF_UP))
        }.toMap()
        realizedToday = realized.setScale(0, RoundingMode.HALF_UP)
    }

    /** 오늘 손익을 계산하는 데 시세가 필요한 종목. 오늘 다 판 종목도 전일 종가가 필요하다. */
    val quotesNeeded: Set<String> = days.filterValues { it.startQty > 0 || it.endQty > 0 || it.releasedQty > 0 }.keys

    /**
     * 오늘 손익 = 지금 평가금액 + 오늘 판 돈 - 오늘 산 돈 - 어제 종가로 잰 처음 평가금액.
     * 어제부터 가진 것은 팔았든 안 팔았든 전일 종가와, 오늘 산 것은 산 가격과 비교하게 된다. 오늘 매매의 수수료와 세금을 포함한다.
     * 필요한 시세가 하나라도 없으면 null
     */
    fun dayProfit(quotes: Map<String, Quote?>): BigDecimal? {
        var total = BigDecimal.ZERO
        for ((code, day) in days) {
            total += day.cash
            if (code !in quotesNeeded) continue
            val quote = quotes[code] ?: return null
            total += quote.price * (day.endQty + day.releasedQty).toBigDecimal() - quote.basePrice * day.startQty.toBigDecimal()
        }
        return total.setScale(0, RoundingMode.HALF_UP)
    }

    /** 지금까지 사고판 돈의 합. 모의 실행의 남은 가상 현금을 계산할 때 쓴다. */
    val cashFlow: BigDecimal = orders.sumOf {
        val amount = it.filledPrice * it.filledQty.toBigDecimal()
        if (it.side == Side.BUY) costs.paid(amount).negate() else costs.received(amount)
    }.setScale(0, RoundingMode.DOWN)

    /** 자동매매를 멈춘 종목과 이유 */
    val stops: Map<String, TradePositionStop> = stops.filter { it.releasedAt == null }.associateBy { it.stockCode }

    /** 자동매매가 산 것보다 더 판 수량. ALL 설정에서 원래 보유분을 팔았을 때 생긴다. */
    fun soldBeyondPosition(stockCode: String): Long = beyond[stockCode] ?: 0

    val open: List<TradeOrder> = orders.filter { it.status.open }

    /** 오늘 증권사로 보냈거나 보냈을 수 있는 주문 수. 모의 실행이면 기록한 주문 수. */
    val ordersToday: Int = orders.count { it.orderDate == today && it.status != OrderStatus.NOT_SENT }

    /** 오늘 산 금액. 아직 체결되지 않은 수량은 전부 체결된다고 보고 더한다. */
    val boughtToday: BigDecimal = orders.filter { it.orderDate == today && it.side == Side.BUY }.sumOf(::exposure)

    /** 종목에 들어간 금액: 남은 매입금액과 체결을 기다리는 매수 금액 */
    fun invested(stockCode: String): BigDecimal =
        (positions[stockCode]?.cost ?: BigDecimal.ZERO) +
            open.filter { it.stockCode == stockCode && it.side == Side.BUY }.sumOf { it.price * (it.qty - it.filledQty).toBigDecimal() }

    /** 보유했거나 매수가 진행 중인 종목 */
    val activeStocks: Set<String> = positions.keys + open.filter { it.side == Side.BUY }.map { it.stockCode }

    private fun exposure(order: TradeOrder): BigDecimal {
        val filled = order.filledPrice * order.filledQty.toBigDecimal()
        return if (order.status.open) filled + order.price * (order.qty - order.filledQty).toBigDecimal() else filled
    }
}
