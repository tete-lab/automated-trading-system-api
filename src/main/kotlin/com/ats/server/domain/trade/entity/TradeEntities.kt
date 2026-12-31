package com.ats.server.domain.trade.entity

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** 계좌별 자동매매 설정. RSI 기준값은 member_account의 buy_rsi, sell_rsi를 그대로 쓴다. */
@Entity
@Table(name = "trade_setting")
class TradeSetting(
    @Id @Column(name = "account_id")
    val accountId: Long,

    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "mode", nullable = false, length = 10)
    var mode: TradeMode = TradeMode.OFF,
    @Column(name = "stopped", nullable = false)
    var stopped: Boolean = false,
    /** 즉시 정지를 누른 횟수. 정지를 푸는 동안 다시 눌렀는지 알아본다. */
    @Column(name = "stop_count", nullable = false)
    var stopCount: Int = 0,
    @Column(name = "live_confirmed_at")
    var liveConfirmedAt: LocalDateTime? = null,

    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "sell_scope", nullable = false, length = 10)
    var sellScope: SellScope = SellScope.AUTO_ONLY,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "cross_basis", nullable = false, length = 10)
    var crossBasis: CrossBasis = CrossBasis.SMA,
    @Column(name = "short_period", nullable = false)
    var shortPeriod: Int = 5,
    @Column(name = "long_period", nullable = false)
    var longPeriod: Int = 20,
    @Column(name = "rsi_period", nullable = false)
    var rsiPeriod: Int = 14,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "buy_combine", nullable = false, length = 3)
    var buyCombine: Combine = Combine.OR,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "sell_combine", nullable = false, length = 3)
    var sellCombine: Combine = Combine.OR,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "sell_order_type", nullable = false, length = 10)
    var sellOrderType: OrderType = OrderType.MARKET,

    @Column(name = "per_order_amount", nullable = false)
    var perOrderAmount: Long = 500_000,
    @Column(name = "daily_buy_amount", nullable = false)
    var dailyBuyAmount: Long = 1_000_000,
    @Column(name = "daily_order_count", nullable = false)
    var dailyOrderCount: Int = 10,
    @Column(name = "per_stock_amount", nullable = false)
    var perStockAmount: Long = 500_000,
    @Column(name = "max_positions", nullable = false)
    var maxPositions: Int = 5,
    @Column(name = "daily_loss_limit", nullable = false)
    var dailyLossLimit: Long = 100_000,
    @Column(name = "max_quote_age_sec", nullable = false)
    var maxQuoteAgeSec: Int = 60,
    /** 모의 실행을 시작할 때 있다고 보는 돈 */
    @Column(name = "virtual_cash", nullable = false)
    var virtualCash: Long = 10_000_000,

    /** 이 날짜에는 손실 한도에 걸려 새로 사지 않는다. */
    @Column(name = "loss_halt_date")
    var lossHaltDate: LocalDate? = null,
    @Column(name = "updated_at", nullable = false)
    var updatedAt: LocalDateTime,
)

/** 계좌, 기준일, 종목마다 한 줄. 신호가 없는 종목도 이유와 함께 남긴다. */
@Entity
@Table(name = "trade_signal", uniqueConstraints = [UniqueConstraint(name = "uk_trade_signal", columnNames = ["account_id", "base_date", "stock_code"])])
class TradeSignal(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) @Column(name = "trade_signal_id")
    val id: Long? = null,
    @Column(name = "account_id", nullable = false)
    val accountId: Long,
    @Column(name = "base_date", nullable = false)
    val baseDate: LocalDate,
    @Column(name = "stock_code", nullable = false, length = 20)
    val stockCode: String,
    @Column(name = "stock_name", nullable = false, length = 100)
    var stockName: String,
    @Column(name = "from_account", nullable = false)
    var fromAccount: Boolean,
    @Column(name = "rank_no")
    var rankNo: Int?,
    @Column(name = "trade_value", precision = 25, scale = 0)
    var tradeValue: BigDecimal?,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "decision", nullable = false, length = 10)
    var decision: Decision,
    @Column(name = "reason", nullable = false, length = 1000)
    var reason: String,
    @Column(name = "close_price", precision = 15, scale = 2)
    var closePrice: BigDecimal?,
    @Column(name = "short_value", precision = 15, scale = 2)
    var shortValue: BigDecimal?,
    @Column(name = "long_value", precision = 15, scale = 2)
    var longValue: BigDecimal?,
    @Column(name = "rsi", precision = 10, scale = 2)
    var rsi: BigDecimal?,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "status", nullable = false, length = 10)
    var status: SignalStatus,
    @Column(name = "status_reason", length = 500)
    var statusReason: String? = null,
    @Column(name = "created_at", nullable = false)
    val createdAt: LocalDateTime,
    @Column(name = "updated_at", nullable = false)
    var updatedAt: LocalDateTime,
)

@Entity
@Table(
    name = "trade_order",
    uniqueConstraints = [
        UniqueConstraint(name = "uk_trade_order_key", columnNames = ["idempotency_key"]),
        // 키움 주문번호는 날마다 다시 쓰고, 모의투자와 실거래가 따로 매긴다.
        UniqueConstraint(name = "uk_trade_order_broker_no", columnNames = ["account_id", "mode", "order_date", "broker_order_no"]),
    ],
    indexes = [Index(name = "idx_trade_order_account", columnList = "account_id, mode, order_date")],
)
class TradeOrder(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) @Column(name = "trade_order_id")
    val id: Long? = null,
    @Column(name = "account_id", nullable = false)
    val accountId: Long,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "mode", nullable = false, length = 10)
    val mode: TradeMode,
    @Column(name = "signal_id", nullable = false)
    val signalId: Long,
    @Column(name = "idempotency_key", nullable = false, length = 120)
    val idempotencyKey: String,
    @Column(name = "stock_code", nullable = false, length = 20)
    val stockCode: String,
    @Column(name = "stock_name", nullable = false, length = 100)
    val stockName: String,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "side", nullable = false, length = 4)
    val side: Side,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "order_type", nullable = false, length = 10)
    val orderType: OrderType,
    @Column(name = "qty", nullable = false)
    val qty: Long,
    /** 지정가 주문의 가격. 시장가 주문이면 주문할 때의 현재가. */
    @Column(name = "price", nullable = false, precision = 15, scale = 2)
    val price: BigDecimal,
    @Column(name = "reason", nullable = false, length = 1000)
    val reason: String,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "status", nullable = false, length = 10)
    var status: OrderStatus,
    @Column(name = "message", length = 500)
    var message: String? = null,
    @Column(name = "order_date", nullable = false)
    val orderDate: LocalDate,
    @Column(name = "requested_at", nullable = false)
    val requestedAt: LocalDateTime,
    @Column(name = "broker_order_no", length = 20)
    var brokerOrderNo: String? = null,
    @Column(name = "filled_qty", nullable = false)
    var filledQty: Long = 0,
    @Column(name = "filled_price", nullable = false, precision = 15, scale = 2)
    var filledPrice: BigDecimal = BigDecimal.ZERO,
    @Column(name = "updated_at", nullable = false)
    var updatedAt: LocalDateTime,
)

/**
 * 자동매매 장부를 믿을 수 없어 멈춘 종목. 사용자가 확인해 자동매매에서 제외하면 releasedAt이 채워지고,
 * 그 전에 산 것은 더 이상 자동매매분이 아니다. 저절로 풀리지는 않는다.
 */
@Entity
@Table(name = "trade_position_stop", indexes = [Index(name = "idx_trade_position_stop_account", columnList = "account_id, mode")])
class TradePositionStop(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) @Column(name = "trade_position_stop_id")
    val id: Long? = null,
    @Column(name = "account_id", nullable = false)
    val accountId: Long,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "mode", nullable = false, length = 10)
    val mode: TradeMode,
    @Column(name = "stock_code", nullable = false, length = 20)
    val stockCode: String,
    @Column(name = "stock_name", nullable = false, length = 100)
    val stockName: String,
    @Column(name = "reason", nullable = false, length = 500)
    val reason: String,
    @Column(name = "stopped_at", nullable = false)
    val stoppedAt: LocalDateTime,
    @Column(name = "released_at")
    var releasedAt: LocalDateTime? = null,
)

@Entity
@Table(
    name = "trade_log",
    indexes = [Index(name = "idx_trade_log_account", columnList = "account_id, last_at"), Index(name = "idx_trade_log_signal", columnList = "signal_id, log_date")],
)
class TradeLog(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) @Column(name = "trade_log_id")
    val id: Long? = null,
    @Column(name = "account_id", nullable = false)
    val accountId: Long,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "mode", nullable = false, length = 10)
    val mode: TradeMode,
    @Column(name = "log_date", nullable = false)
    val logDate: LocalDate,
    @Column(name = "signal_id")
    val signalId: Long? = null,
    @Column(name = "stock_code", length = 20)
    val stockCode: String? = null,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "side", length = 4)
    val side: Side? = null,
    @Column(name = "code", nullable = false, length = 30)
    val code: String,
    @Column(name = "message", nullable = false, length = 500)
    var message: String,
    @Column(name = "repeat_count", nullable = false)
    var repeatCount: Int = 1,
    @Column(name = "first_at", nullable = false)
    val firstAt: LocalDateTime,
    @Column(name = "last_at", nullable = false)
    var lastAt: LocalDateTime,
)

@Entity
@Table(name = "broker_balance")
class BrokerBalance(
    @Id @Column(name = "account_id")
    val accountId: Long,
    @Column(name = "deposit") var deposit: Long? = null,
    @Column(name = "orderable") var orderable: Long? = null,
    @Column(name = "purchase_amount") var purchaseAmount: Long? = null,
    @Column(name = "eval_amount") var evalAmount: Long? = null,
    @Column(name = "profit") var profit: Long? = null,
    @Column(name = "profit_rate", precision = 12, scale = 2) var profitRate: BigDecimal? = null,
    @Column(name = "total_asset") var totalAsset: Long? = null,
    @Column(name = "synced_at") var syncedAt: LocalDateTime? = null,
    @Column(name = "error_message", length = 500) var errorMessage: String? = null,
    @Column(name = "error_at") var errorAt: LocalDateTime? = null,
)

@Entity
@Table(name = "broker_holding", uniqueConstraints = [UniqueConstraint(name = "uk_broker_holding", columnNames = ["account_id", "stock_code"])])
class BrokerHolding(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) @Column(name = "broker_holding_id")
    val id: Long? = null,
    @Column(name = "account_id", nullable = false) val accountId: Long,
    @Column(name = "stock_code", nullable = false, length = 20) val stockCode: String,
    @Column(name = "stock_name", nullable = false, length = 100) var stockName: String,
    @Column(name = "qty", nullable = false) var qty: Long,
    @Column(name = "available_qty", nullable = false) var availableQty: Long,
    @Column(name = "current_price", nullable = false, precision = 15, scale = 2) var currentPrice: BigDecimal,
    @Column(name = "purchase_amount", nullable = false) var purchaseAmount: Long,
    @Column(name = "eval_amount", nullable = false) var evalAmount: Long,
    @Column(name = "profit", nullable = false) var profit: Long,
)

@Entity
@Table(name = "broker_order", uniqueConstraints = [UniqueConstraint(name = "uk_broker_order", columnNames = ["account_id", "order_date", "order_no"])])
class BrokerOrder(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) @Column(name = "broker_order_id")
    val id: Long? = null,
    @Column(name = "account_id", nullable = false) val accountId: Long,
    @Column(name = "order_date", nullable = false) val orderDate: LocalDate,
    @Column(name = "order_no", nullable = false, length = 20) val orderNo: String,
    @Column(name = "original_no", length = 20) var originalNo: String?,
    @Column(name = "stock_code", nullable = false, length = 20) val stockCode: String,
    @Column(name = "stock_name", nullable = false, length = 100) var stockName: String,
    @Enumerated(EnumType.STRING) @JdbcTypeCode(SqlTypes.VARCHAR) @Column(name = "side", length = 4) var side: Side?,
    @Column(name = "kind", nullable = false, length = 60) var kind: String,
    @Column(name = "order_time") var orderTime: LocalTime?,
    @Column(name = "qty", nullable = false) var qty: Long,
    @Column(name = "price", nullable = false, precision = 15, scale = 2) var price: BigDecimal,
    @Column(name = "filled_qty", nullable = false) var filledQty: Long,
    @Column(name = "filled_price", nullable = false, precision = 15, scale = 2) var filledPrice: BigDecimal,
    @Column(name = "remaining_qty", nullable = false) var remainingQty: Long,
)

@Entity
@Table(name = "market_day")
class MarketDay(
    @Id @Column(name = "market_date") val date: LocalDate,
    @Column(name = "is_open", nullable = false) var open: Boolean,
    @Column(name = "open_time") var openTime: LocalTime? = null,
    @Column(name = "close_time") var closeTime: LocalTime? = null,
    @Column(name = "fetched_at", nullable = false) var fetchedAt: LocalDateTime,
)
