package com.ats.server.support

import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.member.entity.Member
import com.ats.server.domain.member.repository.MemberRepository
import com.ats.server.domain.stock.entity.StockDaily
import com.ats.server.domain.stock.entity.StockMaster
import com.ats.server.domain.stock.repository.StockDailyRepository
import com.ats.server.domain.stock.repository.StockMasterRepository
import com.ats.server.domain.sysconfig.entity.SysConfig
import com.ats.server.domain.sysconfig.repository.SysConfigRepository
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import java.math.BigDecimal
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate

/** 2026-06-09(화) 종가로 신호를 만들고 2026-06-10(수)에 주문하는 상황을 만든다. 모두 지어낸 종목과 가격이다. */
class TradeFixture(
    private val fake: FakeBrokers,
    private val members: MemberRepository,
    private val accounts: MemberAccountRepository,
    private val masters: StockMasterRepository,
    private val daily: StockDailyRepository,
    private val configs: SysConfigRepository,
    private val encoder: PasswordEncoder,
    private val jdbc: JdbcTemplate,
) {
    fun clean() {
        jdbc.queryForList("select table_name from information_schema.tables where table_schema = 'PUBLIC' or table_schema = database()", String::class.java)
            .sortedBy { it.lowercase() == "member" } // member_account가 member를 참조한다
            .forEach { jdbc.update("delete from $it") }
    }

    fun systemKeys() {
        configs.saveAll(listOf(SysConfig("MAIN_KIS_APP_KEY", "fake-kis-key", null), SysConfig("MAIN_KIS_APP_SECRET", "fake-kis-secret", null)))
    }

    fun member(email: String): Member = members.save(Member(email = email, password = encoder.encode(PASSWORD), name = email.substringBefore("@")))

    fun account(member: Member, virtual: Boolean = true, key: String = "fake-app-key", number: String = "5000-0001"): MemberAccount = accounts.save(
        MemberAccount(member = member, accountNum = number, accountName = "테스트 계좌", apiKey = key, secretKey = "$key-secret", isVirtual = if (virtual) "Y" else "N"),
    )

    /** 마지막 종가가 lastDate의 것이 되게 넣는다. volume은 거래대금 순위를 정한다. */
    fun stock(code: String, name: String, closes: List<Long>, volume: Long, master: Boolean = true, lastDate: LocalDate = BASE_DATE) {
        if (master) masters.save(StockMaster(code, name, "KOSPI"))
        val days = tradingDays(closes.size, lastDate)
        daily.saveAll(closes.mapIndexed { i, close ->
            val open = closes[maxOf(i - 1, 0)]
            StockDaily(
                stockCode = code, baseDate = days[i], closePrice = close.toBigDecimal(), openPrice = open.toBigDecimal(), highPrice = maxOf(open, close).toBigDecimal(), lowPrice = minOf(open, close).toBigDecimal(),
                volume = volume, volumePrice = BigDecimal(close * volume),
            )
        })
        fake.adjustedBars[code] = days.zip(closes)
        fake.rawBars[code] = days.zip(closes)
        fake.names[code] = name
        fake.prices[code] = closes.last()
        fake.basePrices[code] = closes.last()
    }

    companion object {
        const val PASSWORD = "correct-horse-1"
        val BASE_DATE: LocalDate = LocalDate.of(2026, 6, 9)
        val TRADE_DATE: LocalDate = LocalDate.of(2026, 6, 10)

        fun tradingDays(count: Int, last: LocalDate = BASE_DATE): List<LocalDate> = generateSequence(last) { it.minusDays(1) }
            .filter { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY }.take(count).toList().reversed()

        /** 오르내리며 조금씩 내려가다가 마지막 날 15% 오른다: 골든크로스 */
        fun golden(start: Double = 30_000.0) = wave(start, 1.030, 0.966, 1.15)
        /** 오르내리며 조금씩 올라가다가 마지막 날 15% 내린다: 데드크로스 */
        fun dead(start: Double = 20_000.0) = wave(start, 1.034, 0.970, 0.85)
        fun flat(price: Long = 10_000) = List(BARS) { price }

        private const val BARS = 60
        private fun wave(start: Double, up: Double, down: Double, last: Double): List<Long> {
            var price = start
            return List(BARS) { i ->
                price *= if (i == BARS - 1) last else if (i % 2 == 0) up else down
                price.toLong()
            }
        }
    }
}

@TestConfiguration
class TradeTestConfig {
    @Bean @Primary
    fun testClock(): Clock = clock

    @Bean
    fun tradeFixture(
        members: MemberRepository, accounts: MemberAccountRepository, masters: StockMasterRepository, daily: StockDailyRepository,
        configs: SysConfigRepository, encoder: PasswordEncoder, jdbc: JdbcTemplate,
    ) = TradeFixture(fake, members, accounts, masters, daily, configs, encoder, jdbc)

    companion object {
        val clock = MutableClock(TradeFixture.TRADE_DATE.atTime(10, 0))
        val fake = FakeBrokers(clock)
        fun properties() = mapOf(
            "api.kiwoom.base-url" to "${fake.url}/kiwoom", "api.kiwoom.mock-base-url" to "${fake.url}/kiwoom-mock",
            "api.kis.base-url" to "${fake.url}/kis", "api.kis.mock-base-url" to "${fake.url}/kis-mock",
            "ats.http.broker-timeout-ms" to "1500",
            "ats.autotrade.enabled" to "true", "ats.autotrade.kiwoom-interval-ms" to "0", "ats.autotrade.kiwoom-timeout-ms" to "700",
        )
    }
}
