package com.ats.server.domain.trade.service

import com.ats.server.domain.trade.entity.BrokerOrder
import com.ats.server.domain.trade.repository.TradePositionStopRepository
import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.stock.repository.StockDailyRepository
import com.ats.server.domain.stock.service.TechnicalIndicators
import com.ats.server.domain.trade.dto.*
import com.ats.server.domain.trade.entity.BrokerHolding
import com.ats.server.domain.trade.entity.CrossBasis
import com.ats.server.domain.trade.entity.Decision
import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.SellScope
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.entity.TradeOrder
import com.ats.server.domain.trade.entity.TradeSetting
import com.ats.server.domain.trade.entity.TradeSignal
import com.ats.server.domain.trade.repository.BrokerBalanceRepository
import com.ats.server.domain.trade.repository.BrokerHoldingRepository
import com.ats.server.domain.trade.repository.BrokerOrderRepository
import com.ats.server.domain.trade.repository.TradeLogRepository
import com.ats.server.domain.trade.repository.TradeOrderRepository
import com.ats.server.domain.trade.repository.TradeSignalRepository
import com.ats.server.domain.trade.rule.Ledger
import com.ats.server.domain.trade.rule.OrderGuard
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate

/** 대시보드 조회. DB에 저장된 것만 보여주고 증권사를 부르지 않는다. 본인 계좌인지는 컨트롤러가 먼저 확인한다. */
@Service
class TradeQueryService(
    private val control: TradeControlService,
    private val balances: BrokerBalanceRepository,
    private val holdings: BrokerHoldingRepository,
    private val brokerOrders: BrokerOrderRepository,
    private val orders: TradeOrderRepository,
    private val signals: TradeSignalRepository,
    private val logs: TradeLogRepository,
    private val ledgers: LedgerService,
    private val stops: TradePositionStopRepository,
    private val daily: StockDailyRepository,
    private val market: KisMarketService,
    private val clock: Clock,
    @Value("\${ats.autotrade.live-enabled:false}") private val liveEnabled: Boolean,
    @Value("\${ats.autotrade.enabled:false}") private val autotradeEnabled: Boolean,
    @Value("\${ats.scheduler.enabled:true}") private val schedulerEnabled: Boolean,
) {
    fun dashboard(account: MemberAccount): DashboardRes {
        val accountId = account.memberAccountId!!
        val setting = control.settingOf(accountId)
        val today = LocalDate.now(clock)
        val mode = shownMode(accountId, setting)
        val ledger = ledgers.load(accountId, mode, today)
        val balance = balances.findById(accountId).orElse(null)
        val signalBaseDate = signals.findLatestBaseDate(accountId)
        val excluded = signalBaseDate?.let { signals.findAllByAccountIdAndBaseDate(accountId, it) }.orEmpty().filter { it.decision == Decision.EXCLUDED }.associate { it.stockCode to it.reason }
        return DashboardRes(
            mode = setting.mode,
            stopped = setting.stopped,
            schedulerEnabled = autotradeEnabled && schedulerEnabled,
            liveEnabledOnServer = liveEnabled,
            virtualAccount = account.isVirtual == "Y",
            hasApiKey = account.tradeState().hasKeys,
            blockedReason = OrderGuard.modeProblem(setting, account.tradeState(), liveEnabled)?.message
                ?: "서버의 자동 실행이 꺼져 있습니다. (ATS_AUTOTRADE_ENABLED)".takeUnless { autotradeEnabled && schedulerEnabled },
            setting = setting.toDto(account),
            balance = balance?.syncedAt?.let {
                BalanceRes(balance.deposit, balance.orderable, balance.purchaseAmount, balance.evalAmount, balance.profit, balance.profitRate, balance.totalAsset, it)
            },
            syncError = balance?.errorMessage,
            syncErrorAt = balance?.errorAt,
            holdings = merge(holdings.findAllByAccountId(accountId), ledger, setting, excluded, simulated = mode == TradeMode.DRY_RUN),
            today = TodayRes(ledger.boughtToday, ledger.ordersToday, ledger.realizedToday, ledger.activeStocks.size, setting.lossHaltDate == today),
            signalBaseDate = signalBaseDate,
            openOrders = orders.findAllByAccountIdAndStatusIn(accountId, OrderStatus.entries.filter { it.open }).map(::toRes),
            stoppedPositions = stops.findAllByAccountIdAndReleasedAtIsNullOrderByStockName(accountId).map { StoppedPositionRes(it.stockCode, it.stockName, it.mode, it.reason, it.stoppedAt) },
            virtualCashLeft = if (mode == TradeMode.DRY_RUN) setting.virtualCash.toBigDecimal() + ledger.cashFlow else null,
        )
    }

    fun signals(accountId: Long): SignalsRes {
        val baseDate = signals.findLatestBaseDate(accountId) ?: return SignalsRes(null, null, emptyList())
        val setting = control.settingOf(accountId)
        val ledger = ledgers.load(accountId, shownMode(accountId, setting), LocalDate.now(clock))
        val held = holdings.findAllByAccountId(accountId).filter { it.availableQty > 0 }.map { it.stockCode }.toSet()
        fun sellSkipped(signal: TradeSignal) = signal.decision == Decision.EXCLUDED && sellable(signal.stockCode, ledger, setting, signal.stockCode in held)
        val rows = signals.findAllByAccountIdAndBaseDate(accountId, baseDate)
            .sortedWith(compareBy({ !sellSkipped(it) }, { it.decision }, { it.rankNo ?: Int.MAX_VALUE }, { it.stockCode }))
            .map {
                SignalRes(
                    it.id!!, it.baseDate, it.stockCode, it.stockName, it.fromAccount, it.rankNo, it.tradeValue, it.decision, it.reason,
                    it.closePrice, it.shortValue, it.longValue, it.rsi, it.status, it.statusReason,
                    actionable = when (it.decision) {
                        Decision.BUY -> it.stockCode !in ledger.stops
                        Decision.SELL -> sellable(it.stockCode, ledger, setting, it.stockCode in held)
                        else -> false
                    },
                    sellSkipped = sellSkipped(it),
                )
            }
        return SignalsRes(baseDate, market.nextOpenDay(baseDate), rows)
    }

    fun history(accountId: Long, from: LocalDate, to: LocalDate): HistoryRes {
        val auto = orders.findAllByAccountIdAndOrderDateBetweenOrderByIdDesc(accountId, from, to)
        val autoNumbers = auto.filter { it.brokerOrderNo != null }.map { it.orderDate to it.brokerOrderNo }.toSet()
        return HistoryRes(
            autoOrders = auto.map(::toRes),
            brokerOrders = brokerOrders.findAllByAccountIdAndOrderDateBetweenOrderByOrderDateDescOrderTimeDesc(accountId, from, to)
                .map { toRes(it, auto = (it.orderDate to it.orderNo) in autoNumbers) },
        )
    }

    fun toRes(it: BrokerOrder, auto: Boolean) = BrokerOrderRes(
        it.orderDate, it.orderTime, it.orderNo, it.stockCode, it.stockName, it.side, it.kind, it.qty, it.price,
        it.filledQty, it.filledPrice, it.remainingQty, auto,
    )

    fun logs(accountId: Long): List<LogRes> = logs.findAllByAccountIdOrderByLastAtDescIdDesc(accountId, PageRequest.of(0, 100))
        .map { LogRes(it.id!!, it.lastAt, it.firstAt, it.mode, it.stockCode, it.side, it.code, it.message, it.repeatCount) }

    /** 차트에 겹쳐 그릴 기준선, 신호, 체결 */
    fun chart(accountId: Long, stockCode: String, from: LocalDate, to: LocalDate): ChartRes {
        val setting = control.settingOf(accountId)
        // 기간의 첫날부터 선이 이어지도록 앞쪽 시세를 더 읽는다.
        val rows = daily.findAllByStockCodeAndBaseDateBetweenOrderByBaseDateAsc(stockCode, from.minusDays(150), to)
        val dates = rows.map { it.baseDate }
        val closes = rows.map { it.closePrice.toDouble() }
        val (short, long) = when (setting.crossBasis) {
            CrossBasis.SMA -> average(closes, setting.shortPeriod) to average(closes, setting.longPeriod)
            // MACD는 가격과 단위가 달라 가격 차트에 겹치지 않고, 계산에 쓰는 두 EMA를 보여준다.
            CrossBasis.MACD -> TechnicalIndicators.emaSeries(closes, 12) to TechnicalIndicators.emaSeries(closes, 26)
        }
        fun points(values: List<Double>) = dates.takeLast(values.size).zip(values, ::LinePoint).filter { it.date >= from }

        val auto = orders.findAllByAccountIdAndStockCodeAndOrderDateBetween(accountId, stockCode, from, to)
        val autoNumbers = auto.filter { it.brokerOrderNo != null }.map { it.orderDate to it.brokerOrderNo }.toSet()
        val fills = auto.filter { it.filledQty > 0 }.map { ChartFill(it.orderDate, it.side, it.filledQty, it.filledPrice, it.mode) } +
            brokerOrders.findAllByAccountIdAndOrderDateBetweenOrderByOrderDateDescOrderTimeDesc(accountId, from, to)
                .filter { it.stockCode == stockCode && it.filledQty > 0 && it.side != null && (it.orderDate to it.orderNo) !in autoNumbers }
                .map { ChartFill(it.orderDate, it.side!!, it.filledQty, it.filledPrice, null) }
        return ChartRes(
            shortLabel = if (setting.crossBasis == CrossBasis.SMA) "${setting.shortPeriod}일선" else "EMA 12",
            longLabel = if (setting.crossBasis == CrossBasis.SMA) "${setting.longPeriod}일선" else "EMA 26",
            shortLine = points(short), longLine = points(long),
            signals = signals.findAllByAccountIdAndStockCodeAndBaseDateBetween(accountId, stockCode, from, to)
                .filter { it.decision == Decision.BUY || it.decision == Decision.SELL }.map { ChartSignal(it.baseDate, it.decision, it.reason) },
            fills = fills.sortedBy { it.date },
        )
    }

    private fun average(values: List<Double>, period: Int) =
        if (values.size < period) emptyList() else (period..values.size).map { values.subList(it - period, it).average() }

    /** 꺼져 있을 때는 마지막으로 주문한 모드의 자동매매 보유분을 보여준다. */
    private fun shownMode(accountId: Long, setting: TradeSetting): TradeMode =
        if (setting.mode != TradeMode.OFF) setting.mode else orders.findFirstByAccountIdOrderByIdDesc(accountId)?.mode ?: TradeMode.OFF

    /** 매도 신호가 나오면 자동으로 팔 종목인지. 멈춘 종목은 팔지 않는다. */
    private fun sellable(stockCode: String, ledger: Ledger, setting: TradeSetting, held: Boolean): Boolean =
        stockCode !in ledger.stops && (stockCode in ledger.positions || (!OrderGuard.sellsOnlyAuto(setting, ledger, stockCode) && held))

    private fun merge(rows: List<BrokerHolding>, ledger: Ledger, setting: TradeSetting, excluded: Map<String, String>, simulated: Boolean): List<HoldingRes> {
        fun skipped(code: String, held: Boolean) = excluded[code]?.takeIf { sellable(code, ledger, setting, held) }
        val real = rows.sortedByDescending { it.evalAmount }.map {
            val auto = ledger.positions[it.stockCode]
            HoldingRes(it.stockCode, it.stockName, it.qty, it.currentPrice, it.purchaseAmount, it.evalAmount, it.profit, auto?.qty ?: 0, auto?.cost ?: BigDecimal.ZERO, simulated, skipped(it.stockCode, it.availableQty > 0),
                sellExcluded = setting.sellScope == SellScope.ALL && it.stockCode in ledger.excluded && it.stockCode !in ledger.stops && it.qty > (if (simulated) 0 else auto?.qty ?: 0))
        }
        val codes = rows.map { it.stockCode }.toSet()
        return real + ledger.positions.values.filter { it.stockCode !in codes }
            .map { HoldingRes(it.stockCode, it.stockName, null, null, null, null, null, it.qty, it.cost, simulated, skipped(it.stockCode, false), sellExcluded = false) }
    }

    private fun toRes(order: TradeOrder) = OrderRes(
        order.id!!, order.mode, order.stockCode, order.stockName, order.side, order.orderType, order.qty, order.price, order.status, order.message,
        order.reason, order.filledQty, order.filledPrice, order.orderDate, order.requestedAt, order.brokerOrderNo,
    )

    private fun TradeSetting.toDto(account: MemberAccount) = TradeSettingDto(
        sellScope, crossBasis, shortPeriod, longPeriod, rsiPeriod, account.buyRsi, account.sellRsi, buyCombine, sellCombine, sellOrderType,
        perOrderAmount, dailyBuyAmount, dailyOrderCount, perStockAmount, maxPositions, dailyLossLimit, maxQuoteAgeSec, virtualCash,
    )
}
