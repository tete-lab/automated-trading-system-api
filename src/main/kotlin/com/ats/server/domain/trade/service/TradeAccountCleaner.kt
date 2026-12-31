package com.ats.server.domain.trade.service

import com.ats.server.domain.trade.repository.TradePositionStopRepository
import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.repository.BrokerBalanceRepository
import com.ats.server.domain.trade.repository.BrokerHoldingRepository
import com.ats.server.domain.trade.repository.BrokerOrderRepository
import com.ats.server.domain.trade.repository.TradeOrderRepository
import com.ats.server.domain.trade.repository.TradeSettingRepository
import com.ats.server.global.error.BadRequestException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDateTime

/** 계좌의 키가 바뀌거나 계좌가 지워질 때 자동매매 상태를 정리한다. 계좌를 바꾸는 트랜잭션 안에서만 부른다. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class TradeAccountCleaner(
    private val settings: TradeSettingRepository,
    private val orders: TradeOrderRepository,
    private val balances: BrokerBalanceRepository,
    private val holdings: BrokerHoldingRepository,
    private val brokerOrders: BrokerOrderRepository,
    private val stops: TradePositionStopRepository,
    private val ledgers: LedgerService,
    private val logs: TradeLogService,
    private val clock: Clock,
) {
    /** 끝나지 않은 주문이 있는데 키를 바꾸면 체결을 확인할 방법이 없어진다. */
    fun requireNoOpenOrders(accountId: Long, action: String) {
        settings.lock(accountId) // 지금 주문을 내는 중이면 끝날 때까지 기다린다
        if (orders.findAllByAccountIdAndStatusIn(accountId, OrderStatus.entries.filter { it.open }).isNotEmpty()) {
            throw BadRequestException("끝나지 않은 자동매매 주문이 있습니다. ${action} 전에 주문을 취소하거나 결과를 확인하세요.")
        }
    }

    fun onBrokerAccountChanged(accountId: Long) {
        turnOff(accountId, "계좌의 API 키나 모의투자 여부가 바뀌어 자동매매를 껐습니다.")
        TradeMode.entries.filter { it.sendsOrders }.forEach {
            ledgers.stopAll(accountId, it, "계좌의 API 키나 모의투자 여부가 바뀌어, 자동매매가 산 주식이 지금 계좌에 있는지 확인할 수 없습니다.")
        }
        clearBrokerData(accountId)
    }

    fun onAccountDeleted(accountId: Long) {
        clearBrokerData(accountId)
        settings.deleteById(accountId)
        stops.deleteAllByAccountId(accountId)
        // 주문과 기록은 확인용으로 남긴다.
    }

    fun turnOff(accountId: Long, reason: String) {
        val setting = settings.lock(accountId) ?: return
        if (setting.mode == TradeMode.OFF) return
        logs.event(accountId, setting.mode, "MODE_CHANGED", reason)
        setting.mode = TradeMode.OFF
        setting.liveConfirmedAt = null
        setting.updatedAt = LocalDateTime.now(clock)
    }

    private fun clearBrokerData(accountId: Long) {
        balances.deleteById(accountId)
        holdings.deleteAllByAccountId(accountId)
        brokerOrders.deleteAllByAccountId(accountId)
    }
}
