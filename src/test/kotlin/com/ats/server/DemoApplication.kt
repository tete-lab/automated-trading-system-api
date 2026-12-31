package com.ats.server

import com.ats.server.domain.trade.repository.TradePositionStopRepository
import com.ats.server.domain.trade.repository.TradeOrderRepository
import com.ats.server.domain.trade.entity.TradePositionStop
import com.ats.server.domain.trade.entity.OrderStatus
import com.ats.server.domain.trade.entity.TradeOrder
import com.ats.server.domain.trade.entity.Side
import com.ats.server.domain.trade.entity.OrderType
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.entity.TradeSetting
import com.ats.server.domain.trade.repository.TradeSettingRepository
import com.ats.server.domain.trade.service.BrokerSyncService
import com.ats.server.domain.trade.service.KisMarketService
import com.ats.server.domain.trade.service.SignalService
import com.ats.server.domain.trade.service.TradeExecutor
import com.ats.server.support.FakeBrokers.Holding
import com.ats.server.support.FakeBrokers.OrderBehavior
import com.ats.server.support.TradeFixture
import com.ats.server.support.TradeTestConfig
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.fromApplication
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.with
import org.springframework.context.annotation.Bean
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.concurrent.thread

/**
 * 자동매매 화면 확인용 서버: ./gradlew bootTestRun -Pdemo
 * 메모리 DB, 이 컴퓨터에만 뜨는 가짜 키움/한투, 지어낸 종목을 쓴다. 시각은 늘 거래일 오전 10시부터 흐른다.
 * 로그인: demo@test.dev / correct-horse-1
 */
@TestConfiguration
class DemoData {
    @Bean
    fun seed(
        fixture: TradeFixture, settings: TradeSettingRepository, market: KisMarketService, broker: BrokerSyncService, signals: SignalService, executor: TradeExecutor, orders: TradeOrderRepository, stops: TradePositionStopRepository,
    ) = ApplicationRunner {
        val base = generateSequence(LocalDate.now().minusDays(1)) { it.minusDays(1) }.first { it.dayOfWeek < DayOfWeek.SATURDAY }
        val today = generateSequence(base.plusDays(1)) { it.plusDays(1) }.first { it.dayOfWeek < DayOfWeek.SATURDAY }
        val clock = TradeTestConfig.clock
        val fake = TradeTestConfig.fake
        clock.now = today.atTime(10, 0)
        fixture.systemKeys()
        market.refreshCalendar()

        val member = fixture.member("demo@test.dev")
        val account = fixture.account(member)
        fixture.account(member, virtual = false, key = "fake-live-key", number = "5000-0002")
        fixture.stock("900010", "가상골든전자", TradeFixture.golden(), 9_000_000, lastDate = base)
        fixture.stock("900011", "가상미체결중공업", TradeFixture.golden(20_000.0), 8_000_000, lastDate = base)
        fixture.stock("900012", "가상응답없음바이오", TradeFixture.golden(15_000.0), 7_000_000, lastDate = base)
        fixture.stock("900030", "가상데드물산", TradeFixture.dead(), 6_000_000, lastDate = base)
        repeat(52) { fixture.stock("8%05d".format(it), "가상종목$it", TradeFixture.flat(5_000L + it * 100), 100_000, lastDate = base) }
        fixture.stock("700001", "가상 지수 ETF", TradeFixture.golden(10_000.0), 1_000, master = false, lastDate = base)
        fake.holdings["900030"] = Holding(7, "가상데드물산", 19_000)
        fake.holdings["700001"] = Holding(20, "가상 지수 ETF", 5_000)
        fake.behaviors["900011"] = OrderBehavior.KEEP_OPEN
        fake.behaviors["900012"] = OrderBehavior.HANG_WITHOUT_ACCEPT

        val id = account.memberAccountId!!
        settings.save(TradeSetting(id, TradeMode.MOCK, updatedAt = clock.now).apply { dailyBuyAmount = 2_000_000 })
        broker.sync(id)
        // 거래정지가 풀린 지 얼마 안 된 자동매매 보유 종목: 자동 매도를 판단하지 않는다고 알려야 한다
        fixture.stock("900040", "가상거래재개제약", TradeFixture.flat(12_000), 50_000, lastDate = base)
        fake.zeroVolumeDays["900040"] = TradeFixture.tradingDays(20, base).take(5).toSet()
        fake.holdings["900040"] = Holding(10, "가상거래재개제약", 12_500)
        orders.save(TradeOrder(
            accountId = id, mode = TradeMode.MOCK, signalId = 0, idempotencyKey = "demo-halted", stockCode = "900040", stockName = "가상거래재개제약", side = Side.BUY, orderType = OrderType.LIMIT,
            qty = 10, price = 12_500.toBigDecimal(), reason = "", status = OrderStatus.FILLED, orderDate = base, requestedAt = base.atTime(10, 0), filledQty = 10, filledPrice = 12_500.toBigDecimal(), updatedAt = base.atTime(10, 0),
        ))
        broker.sync(id)
        signals.analyze(id)
        executor.run(id)
        // 응답을 못 받은 주문과 비슷한 주문: 화면에서 연결해 볼 수 있다
        val unknown = orders.findAll().single { it.status == OrderStatus.UNKNOWN }
        fake.manual("900012", "매수", unknown.qty, clock.now.minusMinutes(5))
        broker.sync(id)
        stops.save(TradePositionStop(accountId = id, mode = TradeMode.MOCK, stockCode = "800001", stockName = "가상종목1", reason = "자동매매가 산 수량은 10주인데 키움 잔고는 3주입니다. 모의투자 초기화, 출고, 액면병합 등을 확인하세요.", stoppedAt = clock.now))
        // 자동매매에서 제외한 종목: 설정에서 팔 대상을 전체 보유로 바꾸면 "직접 산 수량은 팔지 않음"과 다시 허용 버튼이 나온다
        stops.save(TradePositionStop(accountId = id, mode = TradeMode.MOCK, stockCode = "700001", stockName = "가상 지수 ETF", reason = "키 변경", stoppedAt = clock.now.minusDays(1), releasedAt = clock.now.minusDays(1)))
        thread(isDaemon = true) { while (true) { Thread.sleep(1000); clock.now = clock.now.plusSeconds(1) } }
    }
}

fun main(args: Array<String>) {
    fromApplication<AutomatedTradingSystemApiApplication>().with(TradeTestConfig::class, DemoData::class)
        .run("--spring.config.location=classpath:/ats-test.yml", *TradeTestConfig.properties().map { "--${it.key}=${it.value}" }.toTypedArray(), *args)
}
