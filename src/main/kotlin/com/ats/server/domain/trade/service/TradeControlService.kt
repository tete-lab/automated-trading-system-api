package com.ats.server.domain.trade.service

import com.ats.server.domain.trade.entity.BrokerOrder
import com.ats.server.domain.trade.repository.BrokerOrderRepository
import com.ats.server.domain.trade.repository.TradePositionStopRepository
import com.ats.server.domain.trade.rule.OrderReconciler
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
import java.time.LocalDate
import java.time.LocalDateTime

/** 사용자가 화면에서 하는 조작: 설정, 모드, 정지, 취소. 모든 기능이 본인 계좌인지 먼저 확인한다. */
@Service
class TradeControlService(
    private val accounts: MemberAccountRepository,
    private val settings: TradeSettingRepository,
    private val orders: TradeOrderRepository,
    private val ledgers: LedgerService,
    private val broker: BrokerSyncService,
    private val brokerOrders: BrokerOrderRepository,
    private val stops: TradePositionStopRepository,
    private val duplicates: DuplicateAccounts,
    private val kiwoom: KiwoomTradeClient,
    private val logs: TradeLogService,
    private val lock: TradeLock,
    private val clock: Clock,
    @Value("\${ats.autotrade.live-enabled:false}") private val liveEnabled: Boolean,
    transactionManager: PlatformTransactionManager,
) {
    // 기본 설정을 만들 때만 쓴다. 그 밖의 변경은 모두 lock으로 한다.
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
        change(memberId, accountId, withAccount = true) { setting ->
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
            setting.virtualCash = req.virtualCash
            logs.event(accountId, setting.mode, "SETTING_CHANGED", describe(req))
        }
    }

    private fun describe(req: TradeSettingDto): String {
        val cross = if (req.crossBasis == CrossBasis.SMA) "이동평균 ${req.shortPeriod}/${req.longPeriod}일" else "MACD"
        val scope = if (req.sellScope == SellScope.ALL) "계좌 전체 보유" else "자동매매분만"
        return "규칙 변경: $cross, RSI(${req.rsiPeriod}) ${req.buyRsi}/${req.sellRsi}, 매수 ${req.buyCombine}, 매도 ${req.sellCombine}, " +
            "매도 대상 $scope(${if (req.sellOrderType == OrderType.MARKET) "시장가" else "지정가"}), 1회 ${req.perOrderAmount}원, 하루 매수 ${req.dailyBuyAmount}원, " +
            "하루 ${req.dailyOrderCount}건, 종목당 ${req.perStockAmount}원, 최대 ${req.maxPositions}종목, 하루 손실 ${req.dailyLossLimit}원, 시세 ${req.maxQuoteAgeSec}초, 가상 현금 ${req.virtualCash}원"
    }

    fun changeMode(memberId: Long, accountId: Long, mode: TradeMode, confirmAccountNum: String?) {
        val verifiedKey = if (mode == TradeMode.LIVE) verifyLiveAccount(findMine(memberId, accountId), confirmAccountNum) else null
        change(memberId, accountId) { setting ->
            val account = accounts.findById(accountId).orElseThrow()
            val now = LocalDateTime.now(clock)
            val previous = setting.mode
            setting.mode = mode
            setting.liveConfirmedAt = if (mode == TradeMode.LIVE) now else null
            if (mode != TradeMode.OFF) {
                // 정지 상태는 따로 풀어야 하므로 여기서는 나머지 조건만 본다.
                val stopped = setting.stopped
                setting.stopped = false
                val problem = OrderGuard.modeProblem(setting, account.tradeState(), liveEnabled)
                setting.stopped = stopped
                if (problem != null) throw BadRequestException(problem.message) // 트랜잭션이 되돌려져 이전 모드가 그대로 남는다
            }
            if (mode.sendsOrders && duplicates.sendingWith(account).isNotEmpty()) {
                throw BadRequestException("같은 키움 계좌나 앱 키가 다른 등록에서 이미 자동매매 중입니다. 주문이 두 번 나가지 않도록 한 곳에서만 켤 수 있습니다.")
            }
            if (mode == TradeMode.LIVE) requireSameKey(account, verifiedKey)
            logs.event(accountId, mode, "MODE_CHANGED", "거래 모드를 $previous 에서 $mode (으)로 바꿨습니다.")
        }
    }

    /** 새 주문을 바로 막는다. 이미 접수된 주문은 그대로 남으므로 따로 취소해야 한다. */
    fun stop(memberId: Long, accountId: Long) = change(memberId, accountId) { setting ->
        setting.stopped = true
        setting.stopCount++
        setting.liveConfirmedAt = null
        logs.event(accountId, setting.mode, "STOPPED", "즉시 정지했습니다.")
    }

    fun resume(memberId: Long, accountId: Long, confirmAccountNum: String?) {
        val mine = findMine(memberId, accountId)
        val before = settingOf(accountId)
        val stopCount = before.stopCount
        val verifiedKey = if (before.mode == TradeMode.LIVE) verifyLiveAccount(mine, confirmAccountNum) else null
        change(memberId, accountId) { setting ->
            // 계좌를 확인하는 몇 초 사이에 누른 정지가 이긴다.
            if (setting.stopCount != stopCount) throw BadRequestException("확인하는 동안 즉시 정지를 다시 눌러 정지를 풀지 않았습니다. 풀려면 다시 시도하세요.")
            if (setting.mode == TradeMode.LIVE) {
                requireSameKey(accounts.findById(accountId).orElseThrow(), verifiedKey)
                setting.liveConfirmedAt = LocalDateTime.now(clock)
            }
            setting.stopped = false
            logs.event(accountId, setting.mode, "RESUMED", "정지를 풀었습니다.")
        }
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

    /** 확인 필요 주문에 연결할 수 있는 키움 주문. 마지막으로 동기화한 내역에서 찾는다. */
    fun linkCandidates(memberId: Long, accountId: Long, orderId: Long): List<BrokerOrder> {
        findMine(memberId, accountId)
        return linkable(findOrder(accountId, orderId))
    }

    /** 확인 필요 주문을 사용자가 고른 키움 주문번호에 연결한다. 체결과 상태는 그 주문의 내역을 따른다. */
    fun link(memberId: Long, accountId: Long, orderId: Long, orderNo: String): String {
        findMine(memberId, accountId)
        requireUnlinked(findOrder(accountId, orderId))
        broker.sync(accountId) ?: throw BadRequestException(SYNC_NEEDED)
        val number = orderNo.trim().trimStart('0')
        change(memberId, accountId) { setting ->
            val order = findOrder(accountId, orderId)
            if (order.brokerOrderNo == number) return@change // 방금 동기화하면서 같은 주문으로 맞춰졌다
            requireUnlinked(order)
            if (linkable(order).none { it.orderNo == number }) {
                throw BadRequestException("연결할 수 없는 주문번호입니다. 같은 날, 같은 종목, 같은 매매 방향과 수량이고 다른 자동 주문에 연결되지 않은 주문만 고를 수 있습니다.")
            }
            order.brokerOrderNo = number
            order.status = OrderStatus.ACCEPTED
            order.message = "사용자가 키움 주문 $number 에 연결했습니다."
            order.updatedAt = LocalDateTime.now(clock)
            logs.event(accountId, setting.mode, "LINKED", "주문 ${order.id}을(를) 키움 주문 $number 에 연결했습니다.")
        }
        return if (broker.sync(accountId) != null) "키움 주문 $number 에 연결했습니다." else "연결했습니다. 체결 결과는 다음 동기화 때 반영됩니다."
    }

    /**
     * 확인 필요 주문을 사용자가 키움에서 확인한 뒤 접수되지 않은 것으로 정리한다.
     * 지금 키움 내역을 읽을 수 없거나 우리 주문일 수 있는 주문이 있으면 막는다. 잘못 정리하면 한도에서 빠져 더 살 수 있다.
     */
    fun confirmNotPlaced(memberId: Long, accountId: Long, orderId: Long) {
        findMine(memberId, accountId)
        val before = findOrder(accountId, orderId)
        if (before.status != OrderStatus.UNKNOWN) throw BadRequestException("확인이 필요한 주문이 아닙니다.")
        if (before.requestedAt.isAfter(LocalDateTime.now(clock).minusMinutes(1))) throw BadRequestException("키움 내역에 늦게 나타날 수 있습니다. 1분 뒤에 다시 확인하세요.")
        broker.sync(accountId) ?: throw BadRequestException(SYNC_NEEDED)
        change(memberId, accountId) { setting ->
            val order = findOrder(accountId, orderId)
            if (order.status != OrderStatus.UNKNOWN) throw BadRequestException("방금 키움 주문내역에서 찾아 맞췄습니다. 화면을 새로 고치세요.")
            val similar = linkable(order).filter { OrderReconciler.maybeOurs(order, it) }
            if (similar.isNotEmpty()) {
                throw BadRequestException("키움에 비슷한 주문이 있어 접수되지 않은 것으로 처리할 수 없습니다. 주문번호 ${similar.joinToString { it.orderNo }} 중에서 골라 연결하세요.")
            }
            if (order.brokerOrderNo == null) {
                order.status = OrderStatus.NOT_SENT
                order.message = "사용자가 키움에서 접수되지 않은 것을 확인했습니다."
            } else {
                // 접수는 됐지만 지난 내역에서 찾을 수 없는 주문
                order.status = OrderStatus.EXPIRED
                order.message = "키움 내역에서 찾을 수 없어 사용자가 확인하고 끝냈습니다."
            }
            order.updatedAt = LocalDateTime.now(clock)
            logs.event(accountId, setting.mode, "RESOLVED", "주문 ${order.id}: ${order.message}")
        }
    }

    private fun requireUnlinked(order: TradeOrder) {
        if (order.status != OrderStatus.UNKNOWN || order.brokerOrderNo != null) throw BadRequestException("주문번호를 연결할 수 있는 주문이 아닙니다.")
    }

    private fun linkable(order: TradeOrder): List<BrokerOrder> {
        val used = orders.findAllByAccountIdAndOrderDateIn(order.accountId, listOf(order.orderDate)).mapNotNull { it.brokerOrderNo }.toSet()
        return brokerOrders.findAllByAccountIdAndOrderDate(order.accountId, order.orderDate).filter { it.orderNo !in used && OrderReconciler.linkable(order, it) }
    }

    /** 멈춘 종목을 자동매매에서 제외한다. 지금까지 산 것은 사용자의 주식이 되고, 다음 신호부터 새로 거래할 수 있다. */
    fun releasePosition(memberId: Long, accountId: Long, stockCode: String) = change(memberId, accountId) { setting ->
        val now = LocalDateTime.now(clock)
        if (orders.findAllByAccountIdAndStatusIn(accountId, OrderStatus.entries.filter { it.open }).any { it.stockCode == stockCode }) {
            throw BadRequestException("이 종목에 끝나지 않은 자동 주문이 있습니다. 주문을 먼저 정리하세요.")
        }
        val active = stops.findAllByAccountIdAndReleasedAtIsNullOrderByStockName(accountId).filter { it.stockCode == stockCode }
        if (active.isEmpty()) throw BadRequestException("자동매매를 멈춘 종목이 아닙니다.")
        active.forEach { it.releasedAt = now }
        logs.event(accountId, setting.mode, "POSITION_RELEASED", "${active.first().stockName}을(를) 자동매매에서 제외했습니다. 매도 대상이 전체 보유여도, 다시 허용하기 전에는 지금 가진 수량을 자동으로 팔지 않습니다.")
    }

    /** 제외한 종목에서 직접 산 주식도 다시 자동으로 팔게 한다. 매도 대상이 전체 보유일 때만 뜻이 있으므로 그때만 받는다. */
    fun allowSell(memberId: Long, accountId: Long, stockCode: String) = change(memberId, accountId) { setting ->
        if (setting.sellScope != SellScope.ALL) throw BadRequestException("매도 대상이 '계좌의 전체 보유'일 때만 허용할 수 있습니다.")
        if (stockCode !in ledgers.load(accountId, setting.mode, LocalDate.now(clock)).excluded) throw BadRequestException("자동매매에서 제외한 종목이 아닙니다.")
        ledgers.allowSell(accountId, setting.mode, stockCode)
    }

    private fun findOrder(accountId: Long, orderId: Long): TradeOrder = orders.findByIdAndAccountId(orderId, accountId)
        ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "주문을 찾을 수 없습니다.")

    private fun change(memberId: Long, accountId: Long, withAccount: Boolean = false, block: (TradeSetting) -> Unit) {
        findMine(memberId, accountId)
        settingOf(accountId)
        lock.run(accountId, withAccount) { locked ->
            val setting = locked!!
            block(setting)
            setting.updatedAt = LocalDateTime.now(clock)
        }
    }

    /**
     * 사용자가 입력한 번호, 등록한 번호, 앱 키의 실제 계좌번호가 모두 같아야 한다. 하나라도 확인할 수 없으면 켜지 않는다.
     * 확인한 앱 키를 돌려준다. 저장할 때 키가 그대로인지 다시 본다.
     */
    private fun verifyLiveAccount(account: MemberAccount, entered: String?): String? {
        fun digits(value: String) = value.filter { it.isLetterOrDigit() }
        if (entered == null || digits(entered) != digits(account.accountNum)) {
            throw BadRequestException("실거래를 켜려면 이 계좌의 계좌번호를 정확히 입력해야 합니다.")
        }
        if (!liveEnabled) throw BadRequestException("서버에서 실거래가 허용되지 않았습니다. (ATS_LIVE_TRADING_ENABLED)")
        if (account.isVirtual == "Y") throw BadRequestException("실거래 계좌가 아닙니다.")
        val actual = try {
            digits(broker.accountNumber(account))
        } catch (e: Exception) {
            throw BadRequestException("앱 키의 실제 계좌번호를 키움에서 확인하지 못해 실거래를 켜지 않았습니다. 잠시 뒤 다시 시도하세요.")
        }
        // 키움은 뒤에 계좌 종류 2자리를 붙인 10자리로 답한다.
        val registered = digits(account.accountNum)
        if (registered != actual && !(registered.length == 8 && actual.length == 10 && actual.startsWith(registered))) {
            throw BadRequestException("등록한 계좌번호와 앱 키의 실제 계좌가 다릅니다. 설정에서 계좌번호와 앱 키를 확인하세요.")
        }
        return account.apiKey
    }

    private fun requireSameKey(account: MemberAccount, verifiedKey: String?) {
        if (verifiedKey == null || account.apiKey != verifiedKey) throw BadRequestException("확인하는 동안 설정이 바뀌었습니다. 다시 시도하세요.")
    }

    companion object {
        private const val SYNC_NEEDED = "키움 주문내역을 읽지 못해 처리하지 않았습니다. 잠시 뒤 다시 시도하세요."
    }
}
