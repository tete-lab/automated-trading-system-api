package com.ats.server.domain.trade.service

import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.trade.repository.TradeSettingRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 자동매매 예약 실행. ATS_AUTOTRADE_ENABLED=true 일 때만 만들어진다.
 * 자동매매 화면을 한 번이라도 연 계좌(설정이 있는 활성 계좌)만 다룬다.
 */
@Component
@ConditionalOnProperty(name = ["ats.autotrade.enabled"], havingValue = "true")
class TradeScheduler(
    private val settings: TradeSettingRepository,
    private val accounts: MemberAccountRepository,
    private val market: KisMarketService,
    private val broker: BrokerSyncService,
    private val signals: SignalService,
    private val executor: TradeExecutor,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 지표 계산(17:30)과 추천 메일(18:00)이 끝난 뒤 다음 거래일 신호를 만든다. */
    @Scheduled(cron = "0 15 18 * * MON-FRI", zone = "Asia/Seoul")
    fun analyzeAfterClose() = analyzeAll()

    /** 전날 저녁에 서버가 꺼져 있었거나 수집이 늦었을 때를 위해 장 전에 한 번 더 한다. */
    @Scheduled(cron = "0 20 8 * * MON-FRI", zone = "Asia/Seoul")
    fun analyzeBeforeOpen() = analyzeAll()

    /** 장중 1분마다: 잔고와 체결 동기화, 대기 신호 주문. 주문 시간인지는 주문마다 다시 확인한다. */
    @Scheduled(cron = "0 * 9-15 * * MON-FRI", zone = "Asia/Seoul")
    fun trade() {
        market.refreshCalendar()
        eachAccount("주문") { executor.run(it) }
    }

    private fun analyzeAll() {
        market.refreshCalendar()
        eachAccount("분석") {
            if (accounts.findById(it).orElseThrow().tradeState().hasKeys) broker.sync(it)
            signals.analyze(it)
        }
    }

    private fun eachAccount(name: String, action: (Long) -> Unit) {
        val active = accounts.findAllById(settings.findAll().map { it.accountId }).filter { it.isActive == "Y" }
        for (account in active) {
            try {
                action(account.memberAccountId!!)
            } catch (e: Exception) {
                log.error("자동매매 $name 실패 (계좌 ${account.memberAccountId})", e)
            }
        }
    }
}
