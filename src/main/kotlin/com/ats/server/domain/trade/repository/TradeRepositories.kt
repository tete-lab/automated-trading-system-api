package com.ats.server.domain.trade.repository

import com.ats.server.domain.trade.entity.Side
import com.ats.server.domain.trade.entity.TradePositionStop
import com.ats.server.domain.trade.entity.BrokerBalance
import com.ats.server.domain.trade.entity.BrokerHolding
import com.ats.server.domain.trade.entity.BrokerOrder
import com.ats.server.domain.trade.entity.MarketDay
import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.SignalStatus
import com.ats.server.domain.trade.entity.TradeLog
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.entity.TradeOrder
import com.ats.server.domain.trade.entity.TradeSetting
import com.ats.server.domain.trade.entity.TradeSignal
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.time.LocalDate

interface TradeSettingRepository : JpaRepository<TradeSetting, Long> {
    /** 주문 검사와 저장, 모드 변경, 정지가 서로 끼어들지 못하게 계좌 단위로 잠근다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM TradeSetting s WHERE s.accountId = :accountId")
    fun lock(accountId: Long): TradeSetting?

    fun findAllByModeIn(modes: Collection<TradeMode>): List<TradeSetting>
}

interface TradeSignalRepository : JpaRepository<TradeSignal, Long> {
    fun findAllByAccountIdAndBaseDate(accountId: Long, baseDate: LocalDate): List<TradeSignal>
    fun findAllByAccountIdAndStatus(accountId: Long, status: SignalStatus): List<TradeSignal>
    fun findAllByAccountIdAndStockCodeAndBaseDateBetween(accountId: Long, stockCode: String, from: LocalDate, to: LocalDate): List<TradeSignal>

    @Query("SELECT MAX(s.baseDate) FROM TradeSignal s WHERE s.accountId = :accountId")
    fun findLatestBaseDate(accountId: Long): LocalDate?
}

interface TradeOrderRepository : JpaRepository<TradeOrder, Long> {
    fun findAllByAccountIdAndModeOrderByIdAsc(accountId: Long, mode: TradeMode): List<TradeOrder>
    fun findAllByAccountIdAndOrderDateBetweenOrderByIdDesc(accountId: Long, from: LocalDate, to: LocalDate): List<TradeOrder>
    fun findAllByAccountIdAndStatusIn(accountId: Long, statuses: Collection<OrderStatus>): List<TradeOrder>
    fun findAllByAccountIdAndOrderDateIn(accountId: Long, dates: Collection<LocalDate>): List<TradeOrder>
    fun findAllByAccountIdAndStockCodeAndOrderDateBetween(accountId: Long, stockCode: String, from: LocalDate, to: LocalDate): List<TradeOrder>
    fun findFirstByAccountIdOrderByIdDesc(accountId: Long): TradeOrder?
    fun findByIdAndAccountId(id: Long, accountId: Long): TradeOrder?
    fun countByIdempotencyKeyStartingWithAndStatusIn(prefix: String, statuses: Collection<OrderStatus>): Int
}

interface TradePositionStopRepository : JpaRepository<TradePositionStop, Long> {
    fun findAllByAccountId(accountId: Long): List<TradePositionStop>
    fun findAllByAccountIdAndMode(accountId: Long, mode: TradeMode): List<TradePositionStop>
    fun findAllByAccountIdAndReleasedAtIsNullOrderByStockName(accountId: Long): List<TradePositionStop>
    fun deleteAllByAccountId(accountId: Long)
}

interface TradeLogRepository : JpaRepository<TradeLog, Long> {
    fun findFirstBySignalIdAndLogDateAndModeAndCode(signalId: Long, logDate: LocalDate, mode: TradeMode, code: String): TradeLog?
    fun findAllByAccountIdAndCode(accountId: Long, code: String): List<TradeLog>
    fun findAllByAccountIdOrderByLastAtDescIdDesc(accountId: Long, pageable: Pageable): List<TradeLog>
}

interface BrokerBalanceRepository : JpaRepository<BrokerBalance, Long>

interface BrokerHoldingRepository : JpaRepository<BrokerHolding, Long> {
    fun findAllByAccountId(accountId: Long): List<BrokerHolding>
    fun deleteAllByAccountId(accountId: Long)
}

interface BrokerOrderRepository : JpaRepository<BrokerOrder, Long> {
    fun findAllByAccountIdAndOrderDate(accountId: Long, orderDate: LocalDate): List<BrokerOrder>
    fun findAllByAccountIdAndSideAndFilledQtyGreaterThan(accountId: Long, side: Side, filledQty: Long): List<BrokerOrder>
    fun findAllByAccountIdAndOrderDateBetweenOrderByOrderDateDescOrderTimeDesc(accountId: Long, from: LocalDate, to: LocalDate): List<BrokerOrder>
    fun deleteAllByAccountId(accountId: Long)
}

interface MarketDayRepository : JpaRepository<MarketDay, LocalDate> {
    fun findAllByDateBetween(from: LocalDate, to: LocalDate): List<MarketDay>
}
