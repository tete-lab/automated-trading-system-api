package com.ats.server.domain.trade.service

import com.ats.server.domain.token.dto.TokenFindReq
import com.ats.server.domain.token.service.AppKeys
import com.ats.server.domain.token.service.TokenService
import com.ats.server.domain.trade.entity.MarketDay
import com.ats.server.domain.trade.repository.MarketDayRepository
import com.ats.server.domain.trade.rule.Bar
import com.ats.server.domain.trade.rule.Quote
import com.ats.server.infra.kis.client.KisClient
import com.ats.server.infra.kis.dto.KisApiResult
import com.ats.server.infra.kis.dto.KisPeriodPriceItem
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** 자동매매에 필요한 한투 데이터: 현재가, 수정주가 일봉, 개장일. 실패하면 null을 돌려주고, 부르는 쪽은 주문하지 않는다. */
@Service
class KisMarketService(
    private val kis: KisClient,
    private val tokens: TokenService,
    private val days: MarketDayRepository,
    private val json: ObjectMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private var calendarTriedAt: LocalDateTime? = null

    fun quote(stockCode: String): Quote? = attempt("현재가 $stockCode") {
        val price = call { token, keys -> kis.fetchCurrentPrice(token, keys, stockCode) }.path("output")
        val book = call { token, keys -> kis.fetchAskingPrice(token, keys, stockCode) }
        val current = book.path("output2").path("stck_prpr").asText().ifBlank { price.path("stck_prpr").asText() }
        Quote(
            price = current.toBigDecimal(),
            basePrice = price.path("stck_sdpr").asText().toBigDecimal(),
            at = LocalDate.now(clock).atTime(LocalTime.parse(book.path("output1").path("aspr_acpt_hour").asText(), TIME)),
            tradedToday = price.path("acml_vol").asText().toLong() > 0,
            halted = price.path("temp_stop_yn").asText() == "Y",
            buyBlockedReason = when {
                price.path("sltr_yn").asText() == "Y" -> "정리매매"
                price.path("mang_issu_cls_code").asText() == "Y" -> "관리"
                price.path("mrkt_warn_cls_code").asText() == "02" -> "투자경고"
                price.path("mrkt_warn_cls_code").asText() == "03" -> "투자위험"
                price.path("invt_caful_yn").asText() == "Y" -> "투자유의"
                else -> null
            },
        )
    }

    /** 수정주가 일봉 최대 100일. DB에 저장하지 않는다. */
    fun adjustedBars(stockCode: String, until: LocalDate): List<Bar>? = attempt("일봉 $stockCode") {
        val body = callRaw { token, keys ->
            kis.fetchPeriodPrice(
                token, keys.appKey, keys.secretKey, stockCode, until.minusDays(CALENDAR_DAYS_FOR_100_BARS).format(DATE), until.format(DATE),
                orgAdjPrice = KisClient.ADJUSTED_PRICE,
            )
        }.body
        // 날짜가 비어 있는 줄은 읽지 않는다.
        val node = json.readTree(body)
        check(node.path("rt_cd").asText() == "0") { node.path("msg1").asText() }
        node.path("output2").filter { it.path("stck_bsop_date").asText().isNotBlank() }
            .map { json.treeToValue(it, KisPeriodPriceItem::class.java) }
            .map { Bar(LocalDate.parse(it.date, DATE), it.closePrice.toDouble(), it.volume) }
            .filter { !it.date.isAfter(until) }
            .sortedBy { it.date }
    }

    fun day(date: LocalDate): MarketDay? = days.findById(date).orElse(null)

    /** 다음 개장일. 중간에 모르는 날이 있으면 null */
    fun nextOpenDay(after: LocalDate): LocalDate? = walk(after, 1)

    /** 이전 개장일. 중간에 모르는 날이 있으면 null */
    fun previousOpenDay(before: LocalDate): LocalDate? = walk(before, -1)

    private fun walk(from: LocalDate, step: Long): LocalDate? {
        val known = days.findAllByDateBetween(from.minusDays(MAX_CLOSED_DAYS), from.plusDays(MAX_CLOSED_DAYS)).associateBy { it.date }
        var date = from.plusDays(step)
        while (true) {
            val day = known[date] ?: return null
            if (day.open) return date
            date = date.plusDays(step)
        }
    }

    /** 개장일을 하루 한 번 가져온다. 실패하면 10분 뒤에 다시 시도한다. */
    @Synchronized
    fun refreshCalendar() {
        val now = LocalDateTime.now(clock)
        val today = now.toLocalDate()
        if (day(today)?.fetchedAt?.toLocalDate() == today) return
        if (calendarTriedAt?.let { it > now.minusMinutes(10) && it <= now } == true) return
        calendarTriedAt = now
        attempt("개장일") {
            // 연휴를 지난 뒤에도 직전 거래일을 알 수 있도록 며칠 전부터 받는다. 오늘이 빠지면 오늘부터 한 번 더 받는다.
            val rows = holidays(today.minusDays(MAX_CLOSED_DAYS)).toMutableMap()
            if (today !in rows || today.plusDays(1) !in rows) rows += holidays(today)
            check(today in rows) { "개장일 응답에 오늘이 없습니다." }
            val saved = days.findAllById(rows.keys).associateBy { it.date }
            days.saveAll(rows.map { (date, open) ->
                (saved[date] ?: MarketDay(date, open, fetchedAt = now)).apply { this.open = open; fetchedAt = now }
            })
        }
    }

    private fun holidays(from: LocalDate): Map<LocalDate, Boolean> =
        call { token, keys -> kis.fetchHolidays(token, keys, from.format(DATE)) }.path("output").let { if (it.isArray) it.toList() else listOf(it) }
            .filter { it.path("bass_dt").asText().isNotBlank() }
            .associate { LocalDate.parse(it.path("bass_dt").asText(), DATE) to (it.path("opnd_yn").asText() == "Y") }

    private fun call(request: (String, AppKeys) -> KisApiResult): JsonNode {
        val node = json.readTree(callRaw(request).body)
        check(node.path("rt_cd").asText() == "0") { node.path("msg1").asText() }
        return node
    }

    private fun callRaw(request: (String, AppKeys) -> KisApiResult): KisApiResult {
        val token = tokens.getValidToken(TokenFindReq(null, "KIS")).token
        val keys = tokens.getAppKeys(null, "KIS")
        Thread.sleep(CALL_INTERVAL_MS)
        return request(token, keys)
    }

    private fun <T> attempt(name: String, block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        log.warn("한투 $name 조회 실패: ${e.javaClass.simpleName} ${e.message?.take(200)}")
        null
    }

    companion object {
        private val DATE = DateTimeFormatter.BASIC_ISO_DATE
        private val TIME = DateTimeFormatter.ofPattern("HHmmss")
        private const val CALL_INTERVAL_MS = 100L
        private const val CALENDAR_DAYS_FOR_100_BARS = 150L
        /** 가장 긴 연휴보다 넉넉한 날 수 */
        private const val MAX_CLOSED_DAYS = 14L
    }
}
