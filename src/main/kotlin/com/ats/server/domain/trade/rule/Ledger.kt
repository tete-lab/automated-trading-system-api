package com.ats.server.domain.trade.rule

import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.Side
import com.ats.server.domain.trade.entity.TradeOrder
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate

/** 자동매매가 산 수량. cost는 남은 수량의 매입금액이다. */
data class Position(
    val stockCode: String,
    val stockName: String,
    val qty: Long,
    val cost: BigDecimal,
    /** qty 중 오늘 산 수량과 그 매입금액 */
    val boughtTodayQty: Long,
    val boughtTodayCost: BigDecimal,
)

/** 자동매매 주문 기록으로 계산한 상태. 수수료와 세금은 넣지 않는다. */
class Ledger(private val orders: List<TradeOrder>, private val today: LocalDate) {

    val positions: Map<String, Position>
    val realizedToday: BigDecimal
    private val beyond = mutableMapOf<String, Long>()

    init {
        var realized = BigDecimal.ZERO
        positions = orders.filter { it.filledQty > 0 }.groupBy { it.stockCode }.mapNotNull { (code, trades) ->
            var qty = 0L
            var cost = BigDecimal.ZERO
            var todayQty = 0L
            var todayCost = BigDecimal.ZERO
            for (trade in trades) {
                val amount = trade.filledPrice * trade.filledQty.toBigDecimal()
                if (trade.side == Side.BUY) {
                    qty += trade.filledQty
                    cost += amount
                    if (trade.orderDate == today) {
                        todayQty += trade.filledQty
                        todayCost += amount
                    }
                } else {
                    // ALL 설정에서는 원래 보유분까지 팔아 장부보다 많이 팔 수 있다. 장부에는 자동매매분만 반영한다.
                    val sold = minOf(qty, trade.filledQty)
                    if (trade.filledQty > sold) beyond.merge(code, trade.filledQty - sold, Long::plus)
                    if (sold == 0L) continue
                    val soldCost = cost * sold.toBigDecimal().divide(qty.toBigDecimal(), 10, RoundingMode.HALF_UP)
                    if (trade.orderDate == today) realized += trade.filledPrice * sold.toBigDecimal() - soldCost
                    qty -= sold
                    cost -= soldCost
                    // 먼저 산 것부터 팔린 것으로 본다.
                    if (todayQty > qty) {
                        todayCost = todayCost * qty.toBigDecimal().divide(todayQty.toBigDecimal(), 10, RoundingMode.HALF_UP)
                        todayQty = qty
                    }
                }
            }
            if (qty == 0L) null
            else code to Position(code, trades.last().stockName, qty, cost.setScale(2, RoundingMode.HALF_UP), todayQty, todayCost)
        }.toMap()
        realizedToday = realized.setScale(0, RoundingMode.HALF_UP)
    }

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
