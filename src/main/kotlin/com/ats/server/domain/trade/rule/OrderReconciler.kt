package com.ats.server.domain.trade.rule

import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.OrderType
import com.ats.server.domain.trade.entity.TradeOrder
import com.ats.server.infra.kiwoom.client.KiwoomOrderRow
import java.time.LocalDateTime
import java.time.LocalTime

/** 키움에서 조회한 그날의 주문으로 우리 주문 기록을 맞춘다. 주문을 새로 내거나 다시 보내지 않는다. */
object OrderReconciler {

    /** orders와 rows는 같은 날의 것이다. 바뀐 주문을 돌려준다. */
    fun reconcile(orders: List<TradeOrder>, rows: List<KiwoomOrderRow>, now: LocalDateTime): List<TradeOrder> {
        val changed = mutableListOf<TradeOrder>()
        val byNumber = rows.associateBy { it.orderNo }
        val linked = orders.mapNotNull { it.brokerOrderNo }.toMutableSet()
        for (order in orders) {
            if (!order.mode.sendsOrders) continue
            val before = listOf(order.status, order.message, order.filledQty, order.filledPrice, order.brokerOrderNo)
            // 보내는 도중에 서버가 꺼졌으면 접수 여부를 알 수 없다.
            if (order.status == OrderStatus.SENDING && order.requestedAt.isBefore(now.minusSeconds(SENDING_TIMEOUT_SECONDS))) {
                order.status = OrderStatus.UNKNOWN
                order.message = "보낸 결과가 기록되지 않았습니다. 키움 주문내역에서 확인이 필요합니다."
            }
            if (order.status == OrderStatus.UNKNOWN && order.brokerOrderNo == null) {
                val candidates = rows.filter { it.orderNo !in linked && matches(order, it) }
                if (candidates.size == 1) {
                    order.brokerOrderNo = candidates.single().orderNo
                    linked += candidates.single().orderNo
                    order.status = OrderStatus.ACCEPTED
                    order.message = "응답은 받지 못했지만 키움 주문내역에서 찾아 맞췄습니다."
                } else if (candidates.size > 1) {
                    order.message = "비슷한 주문이 ${candidates.size}건이라 자동으로 맞추지 못했습니다. 확인이 필요합니다."
                }
            }
            val number = order.brokerOrderNo
            if (number != null) {
                val row = byNumber[number]
                if (row != null) apply(order, row, now) else if (order.status.open && order.orderDate < now.toLocalDate()) {
                    order.status = OrderStatus.UNKNOWN
                    order.message = "키움 주문내역에서 주문 $number 을(를) 찾지 못했습니다. 확인이 필요합니다."
                }
            }
            if (before != listOf(order.status, order.message, order.filledQty, order.filledPrice, order.brokerOrderNo)) {
                order.updatedAt = now
                changed += order
            }
        }
        return changed
    }

    private fun matches(order: TradeOrder, row: KiwoomOrderRow): Boolean {
        val time = row.time ?: return false
        val from = order.requestedAt.toLocalTime().minusSeconds(5)
        val until = order.requestedAt.toLocalTime().plusSeconds(MATCH_WINDOW_SECONDS)
        return row.originalNo == null && row.stockCode == order.stockCode && row.side == order.side && row.qty == order.qty &&
            (order.orderType == OrderType.MARKET || row.price.compareTo(order.price) == 0) &&
            time >= from && time <= until
    }

    private fun apply(order: TradeOrder, row: KiwoomOrderRow, now: LocalDateTime) {
        order.filledQty = minOf(row.filledQty, order.qty)
        order.filledPrice = row.filledPrice
        val dayOver = order.orderDate < now.toLocalDate() || now.toLocalTime() >= AFTER_CLOSE
        order.status = when {
            order.filledQty >= order.qty -> OrderStatus.FILLED
            row.remainingQty == 0L -> OrderStatus.CANCELED
            dayOver -> OrderStatus.EXPIRED
            order.filledQty > 0 -> OrderStatus.PARTIAL
            else -> OrderStatus.ACCEPTED
        }
    }

    private const val SENDING_TIMEOUT_SECONDS = 60L
    private const val MATCH_WINDOW_SECONDS = 120L
    private val AFTER_CLOSE: LocalTime = LocalTime.of(15, 40)
}
