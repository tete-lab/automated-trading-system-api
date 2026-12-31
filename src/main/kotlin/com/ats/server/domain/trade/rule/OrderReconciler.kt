package com.ats.server.domain.trade.rule

import com.ats.server.domain.trade.entity.BrokerOrder
import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.OrderType
import com.ats.server.domain.trade.entity.TradeOrder
import com.ats.server.infra.kiwoom.client.KiwoomOrderRow
import java.time.Duration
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
                    order.message = "비슷한 주문이 ${candidates.size}건이라 자동으로 맞추지 못했습니다. 키움 주문번호를 골라 연결하세요."
                }
            }
            val number = order.brokerOrderNo
            if (number != null) {
                val row = byNumber[number]
                if (row != null) apply(order, row, rows, now) else if (order.status.open && order.orderDate < now.toLocalDate()) {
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

    // 키움과 이 서버의 시계는 몇 초씩 다를 수 있어 보낸 시각보다 이른 접수도 받아들인다.
    private fun matches(order: TradeOrder, row: KiwoomOrderRow): Boolean {
        val late = Duration.between(order.requestedAt.toLocalTime(), row.time ?: return false).seconds
        return row.originalNo == null && row.stockCode == order.stockCode && row.side == order.side && row.qty == order.qty &&
            (order.orderType == OrderType.MARKET || row.price.compareTo(order.price) == 0) &&
            late in -CLOCK_SKEW_SECONDS..MATCH_WINDOW_SECONDS
    }

    /** 사용자가 직접 연결할 수 있는 주문: 같은 날, 같은 종목, 방향, 수량의 새 주문. 시각과 가격은 보여주고 사용자가 고른다. */
    fun linkable(order: TradeOrder, row: BrokerOrder): Boolean =
        row.originalNo == null && row.orderDate == order.orderDate && row.stockCode == order.stockCode && row.side == order.side && row.qty == order.qty

    /** 우리 주문일 수 있어 '접수되지 않음'으로 처리하면 안 되는 주문. 시각을 모르면 그렇다고 본다. */
    fun maybeOurs(order: TradeOrder, row: BrokerOrder): Boolean = linkable(order, row) &&
        (row.orderTime?.let { Duration.between(order.requestedAt.toLocalTime(), it).abs() <= SIMILAR_WINDOW } ?: true)

    private fun apply(order: TradeOrder, row: KiwoomOrderRow, rows: List<KiwoomOrderRow>, now: LocalDateTime) {
        order.filledQty = minOf(row.filledQty, order.qty)
        // 자릿수만 다른 같은 값(1000과 1000.00)을 바뀐 것으로 보지 않는다. 바뀐 시각은 잔고와 비교할 때 쓴다.
        if (order.filledPrice.compareTo(row.filledPrice) != 0) order.filledPrice = row.filledPrice
        val dayOver = order.orderDate < now.toLocalDate() || now.toLocalTime() >= AFTER_CLOSE
        // 접수 직후에도 남은 수량이 0으로 올 수 있다. 이 주문을 가리키는 취소 주문이 확인되어야 취소로 본다.
        val canceledQty = rows.filter { it.cancel && it.originalNo == row.orderNo }.sumOf { it.confirmedQty }
        val nothingLeft = row.remainingQty == 0L
        order.status = when {
            order.filledQty >= order.qty -> OrderStatus.FILLED
            nothingLeft && canceledQty >= order.qty - order.filledQty -> OrderStatus.CANCELED
            dayOver -> OrderStatus.EXPIRED
            order.filledQty > 0 -> OrderStatus.PARTIAL
            else -> OrderStatus.ACCEPTED
        }
        if (nothingLeft && order.status.open) order.message = NO_PROOF
        else if (order.message == NO_PROOF) order.message = null
    }

    private const val NO_PROOF = "키움에는 남은 수량이 0인데 체결이나 취소가 확인되지 않아, 끝나지 않은 주문으로 보고 한도에 포함합니다."
    private const val SENDING_TIMEOUT_SECONDS = 60L
    private const val CLOCK_SKEW_SECONDS = 60L
    private const val MATCH_WINDOW_SECONDS = 120L
    private val SIMILAR_WINDOW: Duration = Duration.ofMinutes(10)
    private val AFTER_CLOSE: LocalTime = LocalTime.of(15, 40)
}
