package com.ats.server.domain.trade.service

import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.trade.dto.TradeSettingDto
import com.ats.server.domain.trade.entity.CrossBasis
import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.OrderType
import com.ats.server.domain.trade.entity.SellScope
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.entity.TradeOrder
import com.ats.server.domain.trade.entity.TradeSetting
import com.ats.server.domain.trade.repository.TradeOrderRepository
import com.ats.server.domain.trade.repository.TradeSettingRepository
import com.ats.server.domain.trade.rule.OrderGuard
import com.ats.server.global.error.BadRequestException
import com.ats.server.infra.kiwoom.client.KiwoomTradeClient
import com.ats.server.infra.kiwoom.client.SendResult
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.time.Clock
import java.time.LocalDateTime

/** 사용자가 화면에서 하는 조작: 설정, 모드, 정지, 취소. 모든 기능이 본인 계좌인지 먼저 확인한다. */
@Service
class TradeControlService(
    private val accounts: MemberAccountRepository,
    private val settings: TradeSettingRepository,
    private val orders: TradeOrderRepository,
    private val broker: BrokerSyncService,
    private val kiwoom: KiwoomTradeClient,
    private val logs: TradeLogService,
    private val clock: Clock,
    @Value("\${ats.autotrade.live-enabled:false}") private val liveEnabled: Boolean,
    transactionManager: PlatformTransactionManager,
) {
    // 요청 하나가 영속성 컨텍스트를 같이 쓰므로, 잠근 뒤 최신 값을 읽도록 새 트랜잭션을 쓴다.
    private val transaction = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    // 남의 계좌는 없는 계좌와 똑같이 404로 답한다.
    fun findMine(memberId: Long, accountId: Long): MemberAccount =
        accounts.findByMemberAccountIdAndMemberMemberId(accountId, memberId)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다.")

    /** 처음 열면 모드가 꺼진 기본 설정을 만든다. */
    fun settingOf(accountId: Long): TradeSetting = settings.findById(accountId).orElseGet {
        try {
            transaction.execute { settings.saveAndFlush(TradeSetting(accountId, updatedAt = LocalDateTime.now(clock))) }!!
        } catch (e: DataIntegrityViolationException) {
            settings.findById(accountId).orElseThrow()
        }
    }

    fun updateSetting(memberId: Long, accountId: Long, req: TradeSettingDto) {
        if (req.shortPeriod >= req.longPeriod) throw BadRequestException("단기 기간은 장기 기간보다 짧아야 합니다.")
        if (req.buyRsi >= req.sellRsi) throw BadRequestException("매수 RSI는 매도 RSI보다 작아야 합니다.")
        change(memberId, accountId) { setting ->
            val account = accounts.findById(accountId).orElseThrow()
            account.buyRsi = req.buyRsi
            account.sellRsi = req.sellRsi
            setting.sellScope = req.sellScope
            setting.crossBasis = req.crossBasis
            setting.shortPeriod = req.shortPeriod
            setting.longPeriod = req.longPeriod
            setting.rsiPeriod = req.rsiPeriod
            setting.buyCombine = req.buyCombine
            setting.sellCombine = req.sellCombine
            setting.sellOrderType = req.sellOrderType
            setting.perOrderAmount = req.perOrderAmount
            setting.dailyBuyAmount = req.dailyBuyAmount
            setting.dailyOrderCount = req.dailyOrderCount
            setting.perStockAmount = req.perStockAmount
            setting.maxPositions = req.maxPositions
            setting.dailyLossLimit = req.dailyLossLimit
            setting.maxQuoteAgeSec = req.maxQuoteAgeSec
            logs.event(accountId, setting.mode, "SETTING_CHANGED", describe(req))
        }
    }

    private fun describe(req: TradeSettingDto): String {
        val cross = if (req.crossBasis == CrossBasis.SMA) "이동평균 ${req.shortPeriod}/${req.longPeriod}일" else "MACD"
        val scope = if (req.sellScope == SellScope.ALL) "계좌 전체 보유" else "자동매매분만"
        return "규칙 변경: $cross, RSI(${req.rsiPeriod}) ${req.buyRsi}/${req.sellRsi}, 매수 ${req.buyCombine}, 매도 ${req.sellCombine}, " +
            "매도 대상 $scope(${if (req.sellOrderType == OrderType.MARKET) "시장가" else "지정가"}), 1회 ${req.perOrderAmount}원, 하루 매수 ${req.dailyBuyAmount}원, " +
            "하루 ${req.dailyOrderCount}건, 종목당 ${req.perStockAmount}원, 최대 ${req.maxPositions}종목, 하루 손실 ${req.dailyLossLimit}원, 시세 ${req.maxQuoteAgeSec}초"
    }

    fun changeMode(memberId: Long, accountId: Long, mode: TradeMode, confirmAccountNum: String?) =
        change(memberId, accountId) { setting ->
            val account = accounts.findById(accountId).orElseThrow()
            val now = LocalDateTime.now(clock)
            val previous = setting.mode
            setting.mode = mode
            setting.liveConfirmedAt = if (mode == TradeMode.LIVE) now else null
            if (mode == TradeMode.LIVE) requireConfirmation(account, confirmAccountNum)
            if (mode != TradeMode.OFF) {
                // 정지 상태는 따로 풀어야 하므로 여기서는 나머지 조건만 본다.
                val stopped = setting.stopped
                setting.stopped = false
                val problem = OrderGuard.modeProblem(setting, account.tradeState(), liveEnabled)
                setting.stopped = stopped
                if (problem != null) throw BadRequestException(problem.message) // 트랜잭션이 되돌려져 이전 모드가 그대로 남는다
            }
            logs.event(accountId, mode, "MODE_CHANGED", "거래 모드를 $previous 에서 $mode (으)로 바꿨습니다.")
        }

    /** 새 주문을 바로 막는다. 이미 접수된 주문은 그대로 남으므로 따로 취소해야 한다. */
    fun stop(memberId: Long, accountId: Long) = change(memberId, accountId) { setting ->
        setting.stopped = true
        setting.liveConfirmedAt = null
        logs.event(accountId, setting.mode, "STOPPED", "즉시 정지했습니다.")
    }

    fun resume(memberId: Long, accountId: Long, confirmAccountNum: String?) = change(memberId, accountId) { setting ->
        if (setting.mode == TradeMode.LIVE) {
            requireConfirmation(accounts.findById(accountId).orElseThrow(), confirmAccountNum)
            setting.liveConfirmedAt = LocalDateTime.now(clock)
        }
        setting.stopped = false
        logs.event(accountId, setting.mode, "RESUMED", "정지를 풀었습니다.")
    }

    /** 접수된 자동매매 주문의 남은 수량을 취소한다. 정지 중에도 쓸 수 있다. */
    fun cancel(memberId: Long, accountId: Long, orderId: Long): String {
        val account = findMine(memberId, accountId)
        val order = findOrder(accountId, orderId)
        val number = order.brokerOrderNo
        if (number == null || order.status !in setOf(OrderStatus.ACCEPTED, OrderStatus.PARTIAL)) throw BadRequestException("취소할 수 있는 주문이 아닙니다.")
        if (order.mode == TradeMode.LIVE && !liveEnabled) throw BadRequestException("서버에서 실거래가 허용되지 않아 취소를 보낼 수 없습니다. 키움에서 직접 취소하세요.")
        if ((order.mode == TradeMode.MOCK) != (account.isVirtual == "Y")) throw BadRequestException("주문한 계좌와 지금 계좌의 종류가 다릅니다.")

        val message = when (val result = kiwoom.cancel(broker.session(account), number, order.stockCode)) {
            is SendResult.Accepted -> "취소를 접수했습니다. 결과는 동기화 뒤에 표시됩니다."
            is SendResult.Rejected -> "취소하지 못했습니다. ${result.message}"
            is SendResult.NotSent -> "취소를 보내지 못했습니다. ${result.message}"
            is SendResult.Unknown -> "취소 결과를 확인하지 못했습니다. 동기화로 확인하세요. ${result.message}"
        }
        logs.event(accountId, order.mode, "CANCEL", "주문 $number 취소: $message")
        broker.sync(accountId)
        return message
    }

    /** 확인 필요 주문을 사용자가 키움에서 확인한 뒤 정리한다. 접수되지 않은 것으로만 처리할 수 있다. */
    fun confirmNotPlaced(memberId: Long, accountId: Long, orderId: Long) = change(memberId, accountId) { setting ->
        val order = findOrder(accountId, orderId)
        if (order.status != OrderStatus.UNKNOWN) throw BadRequestException("확인이 필요한 주문이 아닙니다.")
        order.status = OrderStatus.NOT_SENT
        order.message = "사용자가 키움에서 접수되지 않은 것을 확인했습니다."
        order.updatedAt = LocalDateTime.now(clock)
        logs.event(accountId, setting.mode, "RESOLVED", "주문 ${order.id}을(를) 접수되지 않은 것으로 처리했습니다.")
    }

    private fun findOrder(accountId: Long, orderId: Long): TradeOrder = orders.findByIdAndAccountId(orderId, accountId)
        ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "주문을 찾을 수 없습니다.")

    private fun change(memberId: Long, accountId: Long, block: (TradeSetting) -> Unit) {
        findMine(memberId, accountId)
        settingOf(accountId)
        transaction.executeWithoutResult {
            val setting = settings.lock(accountId)!!
            block(setting)
            setting.updatedAt = LocalDateTime.now(clock)
        }
    }

    private fun requireConfirmation(account: MemberAccount, entered: String?) {
        fun digits(value: String) = value.filter { it.isLetterOrDigit() }
        if (entered == null || digits(entered) != digits(account.accountNum)) {
            throw BadRequestException("실거래를 켜려면 이 계좌의 계좌번호를 정확히 입력해야 합니다.")
        }
    }
}
