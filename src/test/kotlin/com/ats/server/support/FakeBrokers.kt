package com.ats.server.support

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 이 컴퓨터에만 뜨는 가짜 키움(실거래, 모의투자)과 한투 서버.
 * 응답 형식은 키움 REST API 문서와 한투 공식 예제에 나온 필드 이름을 따랐다. 실제 서버의 동작을 보장하지는 않는다.
 */
class FakeBrokers(private val clock: Clock) : AutoCloseable {
    enum class OrderBehavior { FILL, KEEP_OPEN, REJECT, ACCEPT_BUT_HANG, HANG_WITHOUT_ACCEPT, ACCEPT_BUT_503, TOO_MANY, REJECT_TOKEN }

    class Holding(var qty: Long, val name: String, val avgPrice: Long)
    class Order(
        val no: String, val code: String, val name: String, val side: String, val qty: Long, val price: Long, val market: Boolean,
        val at: LocalDateTime, var filled: Long, var remaining: Long, var filledPrice: Long,
        /** 취소 주문이면 원래 주문의 번호 */
        val cancels: String? = null,
    )

    data class Call(val server: String, val api: String, val auth: String?, val body: JsonNode?)

    private val json = ObjectMapper()
    private val threads = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val sequence = AtomicInteger(100)
    private val tokenSequence = AtomicInteger()

    val calls = CopyOnWriteArrayList<Call>()
    val holdings = ConcurrentHashMap<String, Holding>()
    val orders = CopyOnWriteArrayList<Order>()
    val prices = ConcurrentHashMap<String, Long>()
    val basePrices = ConcurrentHashMap<String, Long>()
    val names = ConcurrentHashMap<String, String>()
    /** 수정주가(FID_ORG_ADJ_PRC=0). 원주가(1)를 요청하면 rawBars를 준다. */
    val adjustedBars = ConcurrentHashMap<String, List<Pair<LocalDate, Long>>>()
    val rawBars = ConcurrentHashMap<String, List<Pair<LocalDate, Long>>>()
    /** 거래가 없던 날 */
    val zeroVolumeDays = ConcurrentHashMap<String, Set<LocalDate>>()
    val holidays = CopyOnWriteArrayList<LocalDate>()

    @Volatile var behavior = OrderBehavior.FILL
    /** 종목마다 다르게 답할 때 */
    val behaviors = ConcurrentHashMap<String, OrderBehavior>()
    @Volatile var cash = 10_000_000L
    @Volatile var quoteAgeSeconds = 1L
    @Volatile var kiwoomReadFails = false
    @Volatile var rejectNextToken = false
    /** 앱 키에 연결된 실제 계좌번호 */
    @Volatile var accountNumber = "5000000111"
    /** 키움 시계가 이 서버보다 몇 초 빠른지. 음수면 느리다. */
    @Volatile var clockSkewSeconds = 0L
    /** 접수된 주문의 남은 수량을 0으로 알려준다. */
    @Volatile var hideRemaining = false
    @Volatile var kisHangs = false
    @Volatile var tokenFails = false
    /** 이 API에 답하기 직전에 할 일 */
    val before = ConcurrentHashMap<String, () -> Unit>()
    @Volatile var riskFlags: Map<String, String> = emptyMap()

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = threads
        server.createContext("/") { exchange ->
            try {
                handle(exchange)
            } catch (e: Throwable) {
                e.printStackTrace()
                exchange.close()
            }
        }
        server.start()
    }

    fun reset() {
        calls.clear(); holdings.clear(); orders.clear(); prices.clear(); basePrices.clear(); names.clear(); adjustedBars.clear(); rawBars.clear(); zeroVolumeDays.clear(); holidays.clear()
        behaviors.clear(); behavior = OrderBehavior.FILL; cash = 10_000_000; quoteAgeSeconds = 1; kiwoomReadFails = false; rejectNextToken = false; riskFlags = emptyMap()
        accountNumber = "5000000111"; clockSkewSeconds = 0; hideRemaining = false; kisHangs = false; tokenFails = false; before.clear()
    }

    /** 사용자가 키움 앱에서 직접 낸 주문 */
    fun manual(code: String, side: String, qty: Long, at: LocalDateTime = LocalDateTime.now(clock)): Order =
        Order(sequence.incrementAndGet().toString(), code, names[code] ?: code, side, qty, prices.getValue(code), true, at, 0, qty, 0).also { orders += it; fill(it) }

    fun orderCalls(server: String? = null) = calls.filter { it.api in ORDER_APIS && (server == null || it.server == server) }

    fun fillOpenOrders() = orders.filter { it.remaining > 0 }.forEach(::fill)

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val name = path.split("/")[1] // kiwoom, kiwoom-mock, kis
        val text = exchange.requestBody.readAllBytes().decodeToString()
        val body = if (text.isBlank()) null else json.readTree(text)
        val api = exchange.requestHeaders.getFirst("api-id") ?: exchange.requestHeaders.getFirst("tr_id") ?: path.substringAfterLast("/")
        val auth = exchange.requestHeaders.getFirst("Authorization")
        calls += Call(name, api, auth, body)
        before[api]?.invoke()
        when {
            tokenFails && path.endsWith("/oauth2/token") -> reply(exchange, mapOf("message" to "점검 중"), 503)
            path.endsWith("/oauth2/token") -> reply(exchange, mapOf("return_code" to 0, "token" to "${name}-token-${tokenSequence.incrementAndGet()}-${body!!["appkey"].asText()}", "token_type" to "bearer", "expires_dt" to "20990101000000"))
            path.endsWith("/oauth2/revoke") -> reply(exchange, mapOf("return_code" to 0))
            path.endsWith("/oauth2/tokenP") -> reply(exchange, mapOf("access_token" to "kis-token", "token_type" to "Bearer", "access_token_token_expired" to "2099-01-01 00:00:00"))
            name == "kis" -> kis(exchange, api)
            api in ORDER_APIS -> order(exchange, api, body!!)
            else -> account(exchange, api, body!!)
        }
    }

    private fun account(exchange: HttpExchange, api: String, body: JsonNode) {
        if (rejectNextToken) {
            rejectNextToken = false
            return reply(exchange, mapOf("return_code" to 3, "return_msg" to "인증에 실패했습니다[8005:Token이 유효하지 않습니다]"))
        }
        if (kiwoomReadFails) return reply(exchange, mapOf("return_code" to 1, "return_msg" to "점검 중"), 500)
        when (api) {
            "kt00001" -> reply(exchange, mapOf("return_code" to 0, "entr" to pad(cash), "ord_alow_amt" to pad(cash), "100stk_ord_alow_amt" to pad(cash)))
            "ka00001" -> reply(exchange, mapOf("return_code" to 0, "acctNo" to accountNumber))
            "kt00018" -> {
                val rows = holdings.filterValues { it.qty > 0 }.map { (code, h) ->
                    val price = prices[code] ?: h.avgPrice
                    val reserved = orders.filter { it.code == code && it.side == "매도" }.sumOf { it.remaining }
                    mapOf(
                        "stk_cd" to "A$code", "stk_nm" to h.name, "rmnd_qty" to pad(h.qty), "trde_able_qty" to pad(h.qty - reserved),
                        "cur_prc" to pad(price), "pur_amt" to pad(h.qty * h.avgPrice), "evlt_amt" to pad(h.qty * price),
                        "evltv_prft" to pad(h.qty * (price - h.avgPrice)), "crd_tp" to "00",
                    )
                }
                val purchase = holdings.values.sumOf { it.qty * it.avgPrice }
                val value = holdings.entries.sumOf { (code, h) -> h.qty * (prices[code] ?: h.avgPrice) }
                reply(
                    exchange,
                    mapOf(
                        "return_code" to 0, "tot_pur_amt" to pad(purchase), "tot_evlt_amt" to pad(value), "tot_evlt_pl" to pad(value - purchase),
                        "tot_prft_rt" to if (purchase == 0L) "0.00" else "%.2f".format((value - purchase) * 100.0 / purchase),
                        "prsm_dpst_aset_amt" to pad(cash + value), "acnt_evlt_remn_indv_tot" to rows,
                    ),
                )
            }
            "kt00007" -> {
                val date = LocalDate.parse(body["ord_dt"].asText(), DateTimeFormatter.BASIC_ISO_DATE)
                reply(exchange, mapOf("return_code" to 0, "acnt_ord_cntr_prps_dtl" to orders.filter { it.at.toLocalDate() == date }.map {
                    mapOf(
                        "ord_no" to it.no.padStart(7, '0'), "ori_ord" to (it.cancels ?: "").padStart(7, '0'), "stk_cd" to "A${it.code}", "stk_nm" to it.name, "io_tp_nm" to "현금${it.side}",
                        "trde_tp" to if (it.market) "시장가" else "보통", "mdfy_cncl" to if (it.cancels == null) "" else "취소", "cnfm_qty" to pad(if (it.cancels == null) 0 else it.qty), "ord_tm" to it.at.format(DateTimeFormatter.ofPattern("HH:mm:ss")),
                        "ord_qty" to pad(it.qty), "ord_uv" to pad(if (it.market) 0 else it.price), "cntr_qty" to pad(it.filled), "cntr_uv" to pad(it.filledPrice), "ord_remnq" to pad(if (hideRemaining) 0 else it.remaining),
                    )
                }))
            }
            else -> reply(exchange, mapOf("return_code" to 1505, "return_msg" to "없는 API"))
        }
    }

    private fun order(exchange: HttpExchange, api: String, body: JsonNode) {
        val code = body["stk_cd"].asText()
        val behavior = behaviors[code] ?: behavior
        when (behavior) {
            OrderBehavior.REJECT -> return reply(exchange, mapOf("return_code" to 20, "return_msg" to "매수증거금이 부족합니다"))
            OrderBehavior.TOO_MANY -> return reply(exchange, mapOf("return_code" to 5, "return_msg" to "허용된 요청 개수를 초과하였습니다[1700]"), 429)
            OrderBehavior.REJECT_TOKEN -> return reply(exchange, mapOf("return_code" to 3, "return_msg" to "인증에 실패했습니다[8005:Token이 유효하지 않습니다]"))
            OrderBehavior.HANG_WITHOUT_ACCEPT -> { Thread.sleep(2_000); return exchange.close() }
            else -> Unit
        }
        val number = sequence.incrementAndGet().toString()
        if (api == "kt10003") {
            val original = orders.first { it.no == body["orig_ord_no"].asText().trimStart('0') }
            orders += Order(number, code, original.name, original.side, original.remaining, 0, false, LocalDateTime.now(clock), 0, 0, 0, cancels = original.no)
            original.remaining = 0
        } else {
            val market = body["trde_tp"].asText() == "3"
            val qty = body["ord_qty"].asText().toLong()
            val price = if (market) prices.getValue(code) else body["ord_uv"].asText().toLong()
            val order = Order(number, code, names[code] ?: code, if (api == "kt10000") "매수" else "매도", qty, price, market, LocalDateTime.now(clock).plusSeconds(clockSkewSeconds), 0, qty, 0)
            orders += order
            if (behavior != OrderBehavior.KEEP_OPEN) fill(order)
        }
        when (behavior) {
            OrderBehavior.ACCEPT_BUT_HANG -> { Thread.sleep(2_000); exchange.close() }
            OrderBehavior.ACCEPT_BUT_503 -> reply(exchange, mapOf("message" to "temporarily unavailable"), 503)
            else -> reply(exchange, mapOf("return_code" to 0, "return_msg" to "정상", "ord_no" to number.padStart(7, '0'), "dmst_stex_tp" to "KRX"))
        }
    }

    private fun fill(order: Order) {
        val amount = order.price * order.remaining
        val holding = holdings[order.code]
        if (order.side == "매수") {
            cash -= amount
            holdings[order.code] = if (holding == null) Holding(order.remaining, order.name, order.price)
            else Holding(holding.qty + order.remaining, holding.name, (holding.qty * holding.avgPrice + amount) / (holding.qty + order.remaining))
        } else {
            cash += amount
            holding!!.qty -= order.remaining
        }
        order.filled = order.qty
        order.filledPrice = order.price
        order.remaining = 0
    }

    private fun kis(exchange: HttpExchange, api: String) {
        if (kisHangs) { Thread.sleep(3_000); return exchange.close() }
        val query = (exchange.requestURI.query ?: "").split("&").filter { "=" in it }.associate { it.substringBefore("=") to it.substringAfter("=") }
        val code = query["FID_INPUT_ISCD"].orEmpty()
        val price = prices[code]
        when (api) {
            "CTCA0903R" -> {
                val from = LocalDate.parse(query.getValue("BASS_DT"), DateTimeFormatter.BASIC_ISO_DATE)
                reply(exchange, mapOf("rt_cd" to "0", "output" to (0L..24L).map { from.plusDays(it) }.map {
                    val open = it.dayOfWeek !in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) && it !in holidays
                    mapOf("bass_dt" to it.format(DateTimeFormatter.BASIC_ISO_DATE), "opnd_yn" to if (open) "Y" else "N")
                }))
            }
            "FHKST01010100" -> if (price == null) reply(exchange, mapOf("rt_cd" to "1", "msg1" to "없는 종목")) else reply(exchange, mapOf("rt_cd" to "0", "output" to
                mapOf("stck_prpr" to "$price", "stck_sdpr" to "${basePrices[code] ?: price}", "acml_vol" to "1000", "temp_stop_yn" to "N", "sltr_yn" to "N", "mang_issu_cls_code" to "N", "mrkt_warn_cls_code" to "00", "invt_caful_yn" to "N") + riskFlags))
            "FHKST01010200" -> if (price == null) reply(exchange, mapOf("rt_cd" to "1", "msg1" to "없는 종목")) else reply(exchange, mapOf(
                "rt_cd" to "0",
                "output1" to mapOf("aspr_acpt_hour" to LocalDateTime.now(clock).minusSeconds(quoteAgeSeconds).format(DateTimeFormatter.ofPattern("HHmmss"))),
                "output2" to mapOf("stck_prpr" to "$price"),
            ))
            "FHKST03010100" -> reply(exchange, mapOf("rt_cd" to "0", "msg1" to "", "output2" to (if (query["FID_ORG_ADJ_PRC"] == "0") adjustedBars else rawBars)[code].orEmpty().map { (date, close) ->
                mapOf("stck_bsop_date" to date.format(DateTimeFormatter.BASIC_ISO_DATE), "stck_clpr" to "$close", "stck_oprc" to "$close", "stck_hgpr" to "$close", "stck_lwpr" to "$close", "acml_vol" to if (date in zeroVolumeDays[code].orEmpty()) "0" else "1000", "acml_tr_pbmn" to "${close * 1000}")
            }))
            else -> reply(exchange, mapOf("rt_cd" to "1", "msg1" to "없는 API"))
        }
    }

    private fun pad(value: Long) = if (value < 0) "-" + (-value).toString().padStart(14, '0') else value.toString().padStart(15, '0')

    private fun reply(exchange: HttpExchange, body: Map<String, Any?>, status: Int = 200) {
        val bytes = json.writeValueAsBytes(body)
        exchange.responseHeaders.add("Content-Type", "application/json;charset=UTF-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }

    companion object {
        val ORDER_APIS = setOf("kt10000", "kt10001", "kt10003")
    }
}
