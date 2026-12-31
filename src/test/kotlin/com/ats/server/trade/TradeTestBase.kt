package com.ats.server.trade

import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.trade.entity.*
import com.ats.server.domain.trade.repository.*
import com.ats.server.domain.trade.service.*
import com.ats.server.support.FakeBrokers
import com.ats.server.support.LoopbackOnlyResolver
import com.ats.server.support.TradeFixture
import com.ats.server.support.TradeTestConfig
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import java.time.LocalTime
import kotlin.test.assertEquals

@SpringBootTest
@AutoConfigureMockMvc
@Import(TradeTestConfig::class)
abstract class TradeTestBase {
    @Autowired lateinit var fixture: TradeFixture
    @Autowired lateinit var executor: TradeExecutor
    @Autowired lateinit var signalService: SignalService
    @Autowired lateinit var broker: BrokerSyncService
    @Autowired lateinit var market: KisMarketService
    @Autowired lateinit var settings: TradeSettingRepository
    @Autowired lateinit var signals: TradeSignalRepository
    @Autowired lateinit var orders: TradeOrderRepository
    @Autowired lateinit var logs: TradeLogRepository
    @Autowired lateinit var balances: BrokerBalanceRepository
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var json: ObjectMapper

    val clock = TradeTestConfig.clock
    val fake: FakeBrokers = TradeTestConfig.fake
    lateinit var account: MemberAccount
    val accountId get() = account.memberAccountId!!

    protected open val virtual = true

    @BeforeEach
    fun prepare() {
        fixture.clean()
        fake.reset()
        LoopbackOnlyResolver.blocked.clear()
        fixture.systemKeys()
        account = fixture.account(fixture.member(EMAIL), virtual)
        // 개장일은 10분에 한 번만 받으므로, 테스트마다 11분씩 떨어진 시각에 받아 둔다.
        clock.now = TradeFixture.TRADE_DATE.atStartOfDay().plusMinutes(11 * calendarCount++)
        market.refreshCalendar()
        at(10, 0)
    }

    @AfterEach
    fun noOutsideRequests() = assertEquals(emptyList(), LoopbackOnlyResolver.blocked.toList(), "외부 주소로 요청하면 안 된다")

    fun at(hour: Int, minute: Int, day: Long = 0) {
        clock.now = TradeFixture.TRADE_DATE.plusDays(day).atTime(LocalTime.of(hour, minute))
    }

    fun mode(mode: TradeMode, change: TradeSetting.() -> Unit = {}) {
        settings.save(TradeSetting(accountId, mode, updatedAt = clock.now).apply { if (mode == TradeMode.LIVE) liveConfirmedAt = clock.now; change() })
    }

    /** 골든크로스 종목 하나와 신호 없는 종목 하나를 만들고 분석한다. */
    fun goldenSignal(mode: TradeMode = TradeMode.MOCK, change: TradeSetting.() -> Unit = {}): TradeSignal {
        fixture.stock(GOLD, "골든전자", TradeFixture.golden(), 1_000_000)
        fixture.stock(FLAT, "보합상사", TradeFixture.flat(), 500_000)
        mode(mode, change)
        signalService.analyze(accountId)
        return signals.findAllByAccountIdAndBaseDate(accountId, TradeFixture.BASE_DATE).single { it.stockCode == GOLD }
    }

    fun order() = orders.findAll().single()
    fun codes() = logs.findAll().map { it.code }

    fun login(email: String = EMAIL): String = call("POST", "/api/v1/auth/login", null, mapOf("email" to email, "password" to TradeFixture.PASSWORD)).second["accessToken"].asText()

    fun call(method: String, path: String, token: String?, body: Any? = null): Pair<Int, JsonNode> {
        val request = request(HttpMethod.valueOf(method), path)
        token?.let { request.header("Authorization", "Bearer $it") }
        body?.let { request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(it)) }
        val response = mvc.perform(request).andReturn().response
        val text = response.getContentAsString(Charsets.UTF_8)
        return response.status to (if (text.isBlank()) json.createObjectNode() else json.readTree(text))
    }

    companion object {
        const val EMAIL = "me@test.dev"
        const val GOLD = "900010"
        const val FLAT = "900020"
        const val DEAD = "900030"
        private var calendarCount = 0L

        @JvmStatic @DynamicPropertySource
        fun brokers(registry: DynamicPropertyRegistry) = TradeTestConfig.properties().forEach { (key, value) -> registry.add(key) { value } }
    }
}
