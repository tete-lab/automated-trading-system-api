package com.ats.server.domain.trade.dto

import com.ats.server.domain.trade.entity.Combine
import com.ats.server.domain.trade.entity.CrossBasis
import com.ats.server.domain.trade.entity.Decision
import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.OrderType
import com.ats.server.domain.trade.entity.SellScope
import com.ats.server.domain.trade.entity.Side
import com.ats.server.domain.trade.entity.SignalStatus
import com.ats.server.domain.trade.entity.TradeMode
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** 조회와 저장에 같이 쓴다. RSI 기준값은 계좌 설정(member_account)에 저장된다. */
data class TradeSettingDto(
    val sellScope: SellScope,
    val crossBasis: CrossBasis,
    @field:Min(2, message = "단기 기간은 2~59일입니다.") @field:Max(59, message = "단기 기간은 2~59일입니다.")
    val shortPeriod: Int,
    @field:Min(3, message = "장기 기간은 3~60일입니다.") @field:Max(60, message = "장기 기간은 3~60일입니다.")
    val longPeriod: Int,
    @field:Min(2, message = "RSI 기간은 2~30일입니다.") @field:Max(30, message = "RSI 기간은 2~30일입니다.")
    val rsiPeriod: Int,
    @field:Min(1, message = "매수 RSI는 1~99입니다.") @field:Max(99, message = "매수 RSI는 1~99입니다.")
    val buyRsi: Int,
    @field:Min(1, message = "매도 RSI는 1~99입니다.") @field:Max(99, message = "매도 RSI는 1~99입니다.")
    val sellRsi: Int,
    val buyCombine: Combine,
    val sellCombine: Combine,
    val sellOrderType: OrderType,
    @field:Min(1, message = "1회 매수 한도는 1원 이상이어야 합니다.") @field:Max(MAX_AMOUNT, message = "1회 매수 한도가 너무 큽니다.")
    val perOrderAmount: Long,
    @field:Min(1, message = "하루 매수 한도는 1원 이상이어야 합니다.") @field:Max(MAX_AMOUNT, message = "하루 매수 한도가 너무 큽니다.")
    val dailyBuyAmount: Long,
    @field:Min(1, message = "하루 주문 수는 1~100건입니다.") @field:Max(100, message = "하루 주문 수는 1~100건입니다.")
    val dailyOrderCount: Int,
    @field:Min(1, message = "종목당 한도는 1원 이상이어야 합니다.") @field:Max(MAX_AMOUNT, message = "종목당 한도가 너무 큽니다.")
    val perStockAmount: Long,
    @field:Min(1, message = "최대 보유 종목 수는 1~50입니다.") @field:Max(50, message = "최대 보유 종목 수는 1~50입니다.")
    val maxPositions: Int,
    @field:Min(1, message = "하루 손실 한도는 1원 이상이어야 합니다.") @field:Max(MAX_AMOUNT, message = "하루 손실 한도가 너무 큽니다.")
    val dailyLossLimit: Long,
    @field:Min(5, message = "시세 허용 시간은 5~300초입니다.") @field:Max(300, message = "시세 허용 시간은 5~300초입니다.")
    val maxQuoteAgeSec: Int,
    @field:Min(0, message = "가상 현금은 0원 이상이어야 합니다.") @field:Max(MAX_AMOUNT, message = "가상 현금이 너무 큽니다.")
    val virtualCash: Long,
) {
    companion object {
        const val MAX_AMOUNT = 10_000_000_000L
    }
}

/** 실거래를 켜거나 다시 시작할 때는 계좌번호를 직접 입력해야 한다. */
data class ModeChangeReq(val mode: TradeMode, val confirmAccountNum: String? = null)
data class LinkReq(val orderNo: String)
data class ResumeReq(val confirmAccountNum: String? = null)

data class DashboardRes(
    val mode: TradeMode,
    val stopped: Boolean,
    /** 서버가 분석과 주문을 자동으로 실행하는지 (ATS_AUTOTRADE_ENABLED) */
    val schedulerEnabled: Boolean,
    /** 서버가 실거래를 허용하는지 (ATS_LIVE_TRADING_ENABLED) */
    val liveEnabledOnServer: Boolean,
    val virtualAccount: Boolean,
    val hasApiKey: Boolean,
    /** 지금 주문이 나가지 않는 이유. 없으면 null */
    val blockedReason: String?,
    val setting: TradeSettingDto,
    val balance: BalanceRes?,
    val syncError: String?,
    val syncErrorAt: LocalDateTime?,
    val holdings: List<HoldingRes>,
    val today: TodayRes,
    val signalBaseDate: LocalDate?,
    val openOrders: List<OrderRes>,
    /** 장부를 믿을 수 없어 자동매매를 멈춘 종목 */
    val stoppedPositions: List<StoppedPositionRes>,
    /** 모의 실행에서 남은 가상 현금. 다른 모드면 null */
    val virtualCashLeft: BigDecimal?,
)

data class StoppedPositionRes(val stockCode: String, val stockName: String, val mode: TradeMode, val reason: String, val stoppedAt: LocalDateTime)

data class BalanceRes(
    val deposit: Long?, val orderable: Long?, val purchaseAmount: Long?, val evalAmount: Long?,
    val profit: Long?, val profitRate: BigDecimal?, val totalAsset: Long?, val syncedAt: LocalDateTime,
)

data class HoldingRes(
    val stockCode: String, val stockName: String,
    /** 키움 계좌의 보유 수량. 잔고에 없는 종목이면 null */
    val qty: Long?, val currentPrice: BigDecimal?, val purchaseAmount: Long?, val evalAmount: Long?, val profit: Long?,
    /** 현재 모드에서 자동매매가 산 수량과 매입금액 */
    val autoQty: Long, val autoCost: BigDecimal,
    /** 자동매매분이 모의 실행 기록인지 */
    val simulated: Boolean,
    /** 자동으로 팔 수 있는 종목인데 마지막 분석에서 판단하지 않았으면 그 이유. 이 동안은 매도 신호도 나오지 않는다. */
    val sellSkippedReason: String?,
    /** 매도 대상이 전체 보유지만, 자동매매에서 제외한 종목이라 직접 산 수량은 팔지 않으면 true */
    val sellExcluded: Boolean,
)

data class TodayRes(val buyAmount: BigDecimal, val orderCount: Int, val realizedProfit: BigDecimal, val positionCount: Int, val lossHalted: Boolean)

data class SignalRes(
    val id: Long, val baseDate: LocalDate, val stockCode: String, val stockName: String, val fromAccount: Boolean, val rankNo: Int?, val tradeValue: BigDecimal?,
    val decision: Decision, val reason: String, val closePrice: BigDecimal?, val shortValue: BigDecimal?, val longValue: BigDecimal?, val rsi: BigDecimal?,
    val status: SignalStatus, val statusReason: String?,
    /** 매도 신호인데 설정상 팔 수량이 없으면 false */
    val actionable: Boolean,
    /** 자동으로 팔 수 있는 보유 종목인데 판단하지 않았으면 true */
    val sellSkipped: Boolean,
)

data class SignalsRes(val baseDate: LocalDate?, val tradeDate: LocalDate?, val signals: List<SignalRes>)

data class OrderRes(
    val id: Long, val mode: TradeMode, val stockCode: String, val stockName: String, val side: Side, val orderType: OrderType, val qty: Long, val price: BigDecimal,
    val status: OrderStatus, val message: String?, val reason: String, val filledQty: Long, val filledPrice: BigDecimal,
    val orderDate: LocalDate, val requestedAt: LocalDateTime, val brokerOrderNo: String?,
)

data class BrokerOrderRes(
    val orderDate: LocalDate, val orderTime: LocalTime?, val orderNo: String, val stockCode: String, val stockName: String, val side: Side?, val kind: String,
    val qty: Long, val price: BigDecimal, val filledQty: Long, val filledPrice: BigDecimal, val remainingQty: Long, val auto: Boolean,
)

data class HistoryRes(val autoOrders: List<OrderRes>, val brokerOrders: List<BrokerOrderRes>)

data class LogRes(
    val id: Long, val at: LocalDateTime, val firstAt: LocalDateTime, val mode: TradeMode, val stockCode: String?, val side: Side?, val code: String, val message: String, val repeatCount: Int,
)

data class LinePoint(val date: LocalDate, val value: Double)
data class ChartSignal(val date: LocalDate, val decision: Decision, val reason: String)
data class ChartFill(val date: LocalDate, val side: Side, val qty: Long, val price: BigDecimal, val mode: TradeMode?)
data class ChartRes(val shortLabel: String, val longLabel: String, val shortLine: List<LinePoint>, val longLine: List<LinePoint>, val signals: List<ChartSignal>, val fills: List<ChartFill>)

data class MessageRes(val message: String)
