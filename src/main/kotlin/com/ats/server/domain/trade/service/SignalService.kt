package com.ats.server.domain.trade.service

import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.stock.entity.StockDaily
import com.ats.server.domain.stock.repository.StockDailyRepository
import com.ats.server.domain.stock.repository.StockMasterRepository
import com.ats.server.domain.trade.entity.Decision
import com.ats.server.domain.trade.entity.SignalStatus
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.entity.TradeSignal
import com.ats.server.domain.trade.repository.BrokerHoldingRepository
import com.ats.server.domain.trade.repository.BrokerOrderRepository
import com.ats.server.domain.trade.repository.TradeOrderRepository
import com.ats.server.domain.trade.repository.TradeSettingRepository
import com.ats.server.domain.trade.repository.TradeSignalRepository
import com.ats.server.domain.trade.rule.Bar
import com.ats.server.domain.trade.rule.Ledger
import com.ats.server.domain.trade.rule.SignalConfig
import com.ats.server.domain.trade.rule.SignalResult
import com.ats.server.domain.trade.rule.SignalRule
import com.ats.server.global.error.BadRequestException
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.math.abs

data class RankedStock(val stockCode: String, val rank: Int, val tradeValue: BigDecimal)

/** 분석 대상(내 거래 종목 + 거래대금 상위 50)을 정하고, 확정된 일봉으로 신호를 만들어 저장한다. 주문은 하지 않는다. */
@Service
class SignalService(
    private val settings: TradeSettingRepository,
    private val signals: TradeSignalRepository,
    private val orders: TradeOrderRepository,
    private val holdings: BrokerHoldingRepository,
    private val brokerOrders: BrokerOrderRepository,
    private val accounts: MemberAccountRepository,
    private val daily: StockDailyRepository,
    private val masters: StockMasterRepository,
    private val market: KisMarketService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /** 오늘 것은 장이 끝난 뒤(16시)부터 쓴다. */
    fun latestCompletedDate(): LocalDate? {
        val now = LocalDateTime.now(clock)
        val latest = daily.findLatestBaseDate() ?: return null
        val limit = if (now.toLocalTime() >= BAR_COMPLETE_AT) now.toLocalDate() else now.toLocalDate().minusDays(1)
        return if (latest <= limit) latest else daily.findLatestBaseDateBefore(limit.plusDays(1))
    }

    /** 기준일의 신호를 만든다. 이미 주문한 종목은 그대로 두므로 여러 번 실행해도 된다. */
    fun analyze(accountId: Long): Int {
        val baseDate = latestCompletedDate() ?: throw BadRequestException("수집된 시세가 없어 분석할 수 없습니다.")
        val setting = settings.findById(accountId).orElseThrow { BadRequestException("자동매매 설정이 없습니다.") }
        val account = accounts.findById(accountId).orElseThrow { BadRequestException("계좌를 찾을 수 없습니다.") }
        val config = SignalConfig.of(setting, account.buyRsi, account.sellRsi)

        val top = topByTradeValue(baseDate)
        val mine = accountStocks(accountId)
        val ranks = top.associateBy { it.stockCode }
        val codes = (mine.keys + ranks.keys).toList()
        val names = masters.findAllById(codes).associate { it.stockCode to it.stockName }

        val histories = codes.associateWith { daily.findPriceHistory(it, baseDate, PageRequest.of(0, HISTORY_BARS)).reversed() }
        val marketDates = commonDates(histories.values)
        val results = codes.associateWith { code ->
            val result = evaluate(code, histories.getValue(code), marketDates, baseDate, config)
            // 종목 마스터에는 주식만 있다. 직접 산 ETF 등은 추이만 보고 새로 사지 않는다.
            if (code !in names && result.decision == Decision.BUY) {
                result.copy(decision = Decision.NONE, reason = "ETF 등 주식이 아닌 종목은 자동으로 사지 않습니다. ${result.reason}")
            } else result
        }
        save(accountId, baseDate, codes, results, ranks, mine, names)
        return codes.size
    }

    /**
     * 거래대금 상위 종목. 거래량은 싼 주식에 치우치므로 금액으로 잰다.
     * 종목 마스터에 있는 주식만 대상이라 ETF와 ETN은 들어가지 않는다.
     */
    fun topByTradeValue(baseDate: LocalDate): List<RankedStock> {
        val rows = daily.findAllByBaseDate(baseDate)
        val previousCount = daily.findLatestBaseDateBefore(baseDate)?.let(daily::countByBaseDate) ?: 0
        if (rows.size < previousCount * MIN_COLLECTED_RATIO) {
            throw BadRequestException("$baseDate 시세 수집이 끝나지 않았습니다. (${rows.size}종목, 전날 ${previousCount}종목)")
        }
        val stocks = masters.findAllStockCodes().toSet()
        return rows.filter { it.stockCode in stocks }
            .map { it.stockCode to tradeValue(it) }
            .filter { it.second.signum() > 0 }
            .sortedWith(compareByDescending<Pair<String, BigDecimal>> { it.second }.thenBy { it.first })
            .take(TOP_COUNT)
            .mapIndexed { index, (code, value) -> RankedStock(code, index + 1, value) }
    }

    /** 수집 경로에 따라 거래대금 단위가 원이 아닐 수 있다. 종가x거래량과 크게 다르면 그 값을 대신 쓴다. */
    private fun tradeValue(row: StockDaily): BigDecimal {
        val estimated = row.closePrice * (row.volume ?: 0).toBigDecimal()
        val saved = row.volumePrice ?: return estimated
        return if (saved >= estimated.multiply(BigDecimal("0.5")) && saved <= estimated.multiply(BigDecimal("2"))) saved else estimated
    }

    /** 보유 종목, 최근 30일 안에 주문한 종목, 자동매매가 산 종목 */
    private fun accountStocks(accountId: Long): Map<String, String> {
        val today = LocalDate.now(clock)
        val result = linkedMapOf<String, String>()
        holdings.findAllByAccountId(accountId).forEach { result[it.stockCode] = it.stockName }
        brokerOrders.findAllByAccountIdAndOrderDateBetweenOrderByOrderDateDescOrderTimeDesc(accountId, today.minusDays(MY_TRADE_DAYS), today)
            .forEach { result.putIfAbsent(it.stockCode, it.stockName) }
        TradeMode.entries.forEach { mode ->
            Ledger(orders.findAllByAccountIdAndModeOrderByIdAsc(accountId, mode), today).positions.values.forEach { result.putIfAbsent(it.stockCode, it.stockName) }
        }
        return result
    }

    /** 절반 넘는 종목에 시세가 있는 날. 한 종목만 빠진 날을 찾는 기준이다. */
    private fun commonDates(histories: Collection<List<StockDaily>>): List<LocalDate> {
        val counts = histories.flatMap { rows -> rows.map { it.baseDate } }.groupingBy { it }.eachCount()
        val most = counts.values.maxOrNull() ?: 0
        return counts.filterValues { it * 2 > most }.keys.sorted()
    }

    private fun evaluate(code: String, rows: List<StockDaily>, marketDates: List<LocalDate>, baseDate: LocalDate, config: SignalConfig): SignalResult {
        val collected = rows.map { Bar(it.baseDate, it.closePrice.toDouble(), it.volume ?: 0) }
        val problem = when {
            rows.any(::savedBeforeClose) -> "장이 끝나기 전에 수집된 시세가 있음"
            else -> dataProblem(collected, marketDates, baseDate, config)
        } ?: return SignalRule.evaluate(collected, config)

        // 수집된 시세를 믿을 수 없으면 한투에서 수정주가를 새로 받아 이번 판단에만 쓴다.
        val fresh = market.adjustedBars(code, baseDate)
            ?: return SignalRule.excluded("$problem. 한투에서 다시 받지 못했습니다.")
        dataProblem(fresh, emptyList(), baseDate, config)?.let { return SignalRule.excluded(it) }
        return SignalRule.evaluate(fresh, config)
    }

    /** 장중에 수집한 뒤 다시 받지 않은 일봉은 종가가 아니다. */
    private fun savedBeforeClose(row: StockDaily): Boolean {
        val created = row.createdAt ?: return false
        return created.isBefore(row.baseDate.atTime(BAR_COMPLETE_AT))
    }

    private fun dataProblem(bars: List<Bar>, marketDates: List<LocalDate>, baseDate: LocalDate, config: SignalConfig): String? {
        val last = bars.lastOrNull()
        val dates = bars.map { it.date }.toSet()
        val from = bars.firstOrNull()?.date
        return when {
            last?.date != baseDate -> "$baseDate 시세가 없음"
            last.volume <= 0 -> "기준일에 거래가 없음 (거래정지 등)"
            bars.size < config.requiredBars -> "시세가 ${bars.size}일치뿐임 (${config.requiredBars}일 필요)"
            marketDates.any { it > from && it !in dates } -> "중간에 빠진 날이 있음"
            bars.any { it.close <= 0 } -> "종가가 올바르지 않은 날이 있음"
            // 하루 가격제한폭은 30%다. 그보다 크게 변했으면 액면분할 등으로 과거 가격이 맞지 않는 것이다.
            bars.zipWithNext().any { (a, b) -> abs(b.close / a.close - 1) > MAX_DAILY_CHANGE } -> "하루 가격제한폭을 넘는 변화가 있음 (액면분할, 신규 상장 등)"
            else -> null
        }
    }

    private fun save(
        accountId: Long, baseDate: LocalDate, codes: List<String>, results: Map<String, SignalResult>,
        ranks: Map<String, RankedStock>, mine: Map<String, String>, names: Map<String, String>,
    ) = transaction.executeWithoutResult {
        settings.lock(accountId) // 주문과 분석이 같은 신호를 동시에 바꾸지 않게 한다
        val now = LocalDateTime.now(clock)
        signals.findAllByAccountIdAndStatus(accountId, SignalStatus.WAITING).filter { it.baseDate < baseDate }.forEach {
            it.status = SignalStatus.EXPIRED
            it.statusReason = it.statusReason ?: "새 신호가 나와 끝났습니다."
            it.updatedAt = now
        }
        val saved = signals.findAllByAccountIdAndBaseDate(accountId, baseDate).associateBy { it.stockCode }
        // 대상에서 빠진 종목의 예전 판단으로 주문하지 않는다.
        signals.deleteAll(saved.values.filter { it.stockCode !in results && it.status in REPLACEABLE })
        for (code in codes) {
            val result = results.getValue(code)
            val rank = ranks[code]
            val status = if (result.decision == Decision.BUY || result.decision == Decision.SELL) SignalStatus.WAITING else SignalStatus.NONE
            val row = saved[code]
            if (row == null) {
                signals.save(
                    TradeSignal(
                        accountId = accountId, baseDate = baseDate, stockCode = code, stockName = names[code] ?: mine[code] ?: code,
                        fromAccount = code in mine, rankNo = rank?.rank, tradeValue = rank?.tradeValue, decision = result.decision, reason = result.reason,
                        closePrice = result.close, shortValue = result.short, longValue = result.long, rsi = result.rsi,
                        status = status, createdAt = now, updatedAt = now,
                    )
                )
            } else if (row.status in REPLACEABLE) {
                row.fromAccount = code in mine
                row.rankNo = rank?.rank
                row.tradeValue = rank?.tradeValue
                row.decision = result.decision
                row.reason = result.reason
                row.closePrice = result.close
                row.shortValue = result.short
                row.longValue = result.long
                row.rsi = result.rsi
                row.status = status
                row.statusReason = null
                row.updatedAt = now
            }
        }
    }

    companion object {
        const val TOP_COUNT = 50
        private const val HISTORY_BARS = 100
        private const val MY_TRADE_DAYS = 30L
        private const val MIN_COLLECTED_RATIO = 0.8
        private const val MAX_DAILY_CHANGE = 0.31
        private val BAR_COMPLETE_AT: LocalTime = LocalTime.of(16, 0)
        private val REPLACEABLE = setOf(SignalStatus.NONE, SignalStatus.WAITING)
    }
}
