package com.ats.server.domain.trade.service

import com.ats.server.domain.trade.entity.Side
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.entity.TradePositionStop
import com.ats.server.domain.trade.repository.BrokerOrderRepository
import com.ats.server.domain.trade.repository.TradeOrderRepository
import com.ats.server.domain.trade.repository.TradePositionStopRepository
import com.ats.server.domain.trade.rule.Ledger
import com.ats.server.domain.trade.rule.ManualSell
import com.ats.server.domain.trade.rule.TradeCosts
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** 자동매매 장부를 만들고, 믿을 수 없게 된 종목의 자동매매를 멈춘다. */
@Service
class LedgerService(
    private val orders: TradeOrderRepository,
    private val brokerOrders: BrokerOrderRepository,
    private val stops: TradePositionStopRepository,
    private val logs: TradeLogService,
    private val clock: Clock,
    @Value("\${ats.autotrade.fee-rate:0.00015}") private val feeRate: BigDecimal,
    @Value("\${ats.autotrade.mock-fee-rate:0.0035}") private val mockFeeRate: BigDecimal,
    @Value("\${ats.autotrade.sell-tax-rate:0.0020}") private val sellTaxRate: BigDecimal,
) {
    init {
        for (rate in listOf(feeRate, mockFeeRate, sellTaxRate)) {
            require(rate.signum() >= 0 && rate < BigDecimal("0.1")) { "수수료와 세금은 비율로 적습니다. 예: 0.015%는 0.00015" }
        }
    }

    fun load(accountId: Long, mode: TradeMode, today: LocalDate): Ledger {
        val ours = orders.findAllByAccountIdAndModeOrderByIdAsc(accountId, mode)
        val costs = TradeCosts(if (mode == TradeMode.MOCK) mockFeeRate else feeRate, sellTaxRate)
        val allStops = stops.findAllByAccountId(accountId)
        return Ledger(
            ours, today, costs, if (mode.sendsOrders) manualSells(accountId, ours.mapNotNull { it.brokerOrderNo?.let { no -> it.orderDate to no } }.toSet()) else emptyList(),
            allStops.filter { it.mode == mode }, excluded(accountId, allStops),
        )
    }

    /**
     * 제외한 뒤 사용자가 다시 허용한 기록이 없는 종목. 직접 산 주식은 모드와 상관없이 사용자의 것이라 모드를 나누지 않는다.
     * 허용은 trade_log에만 남는다. 그 기록이 없어지면 다시 팔지 않는 쪽이 된다.
     */
    private fun excluded(accountId: Long, allStops: List<TradePositionStop>): Set<String> {
        val released = allStops.filter { it.releasedAt != null }.groupBy { it.stockCode }.mapValues { (_, rows) -> rows.maxOf { it.releasedAt!! } }
        if (released.isEmpty()) return emptySet()
        val allowed = logs.lastByStock(accountId, SELL_ALLOWED)
        return released.filter { (code, at) -> allowed[code]?.isAfter(at) != true }.keys
    }

    /** 제외한 종목의 직접 산 주식도 다시 팔 수 있게 한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun allowSell(accountId: Long, mode: TradeMode, stockCode: String) {
        val stockName = stops.findAllByAccountId(accountId).last { it.stockCode == stockCode }.stockName
        logs.event(accountId, mode, SELL_ALLOWED, "$stockName: 직접 산 주식도 다시 자동으로 팔도록 허용했습니다.", stockCode)
    }

    /** 키움 주문내역 중 자동매매가 내지 않은 매도. 시각을 모르면 그날의 마지막으로 보아 장부를 줄인다. */
    private fun manualSells(accountId: Long, ours: Set<Pair<LocalDate, String>>): List<ManualSell> =
        brokerOrders.findAllByAccountIdAndSideAndFilledQtyGreaterThan(accountId, Side.SELL, 0)
            .filter { (it.orderDate to it.orderNo) !in ours }
            .map { ManualSell(it.stockCode, it.filledQty, it.filledPrice, it.orderDate.atTime(it.orderTime ?: LocalTime.MAX)) }

    @Transactional(propagation = Propagation.MANDATORY)
    fun stop(accountId: Long, mode: TradeMode, stockCode: String, stockName: String, reason: String) {
        if (stops.findAllByAccountIdAndMode(accountId, mode).any { it.stockCode == stockCode && it.releasedAt == null }) return
        stops.save(TradePositionStop(accountId = accountId, mode = mode, stockCode = stockCode, stockName = stockName, reason = reason.take(500), stoppedAt = LocalDateTime.now(clock)))
        logs.event(accountId, mode, "POSITION_STOPPED", "$stockName 자동매매를 멈췄습니다. $reason")
    }

    /** 키가 바뀌면 같은 계좌인지 알 수 없으므로, 자동매매가 산 것으로 적힌 모든 종목을 멈춘다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun stopAll(accountId: Long, mode: TradeMode, reason: String) =
        load(accountId, mode, LocalDate.now(clock)).positions.values.forEach { stop(accountId, mode, it.stockCode, it.stockName, reason) }

    companion object {
        /** LedgerService.excluded가 읽는 기록이라 지우거나 이름을 바꾸면 허용이 풀린다. */
        private const val SELL_ALLOWED = "SELL_ALLOWED"
    }
}
