package com.ats.server.infra.kiwoom.client

import com.ats.server.domain.trade.entity.OrderType
import com.ats.server.domain.trade.entity.Side
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.hc.client5.http.ConnectTimeoutException
import org.apache.hc.client5.http.config.ConnectionConfig
import org.apache.hc.client5.http.config.RequestConfig
import org.apache.hc.client5.http.impl.classic.HttpClients
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder
import org.apache.hc.core5.util.Timeout
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.DefaultResponseErrorHandler
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestTemplate
import java.math.BigDecimal
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLHandshakeException

/** 접속 정보. 계좌마다 모의투자와 실거래 주소가 다르다. */
class KiwoomSession(val accountId: Long, val virtual: Boolean, val token: String)

data class KiwoomDeposit(val deposit: Long, val orderable: Long)
data class KiwoomHolding(
    val stockCode: String, val stockName: String, val qty: Long, val availableQty: Long,
    val currentPrice: BigDecimal, val purchaseAmount: Long, val evalAmount: Long, val profit: Long,
)
data class KiwoomBalance(
    val purchaseAmount: Long, val evalAmount: Long, val profit: Long, val profitRate: BigDecimal, val totalAsset: Long,
    val holdings: List<KiwoomHolding>,
)
data class KiwoomOrderRow(
    val orderNo: String, val originalNo: String?, val stockCode: String, val stockName: String, val side: Side?, val kind: String,
    val time: LocalTime?, val qty: Long, val price: BigDecimal, val filledQty: Long, val filledPrice: BigDecimal, val remainingQty: Long,
    /** 다른 주문(originalNo)을 취소하는 주문인지, 그리고 키움이 확인한 수량 */
    val cancel: Boolean = false, val confirmedQty: Long = 0,
)

/** 조회 실패. authFailed면 토큰을 새로 받아야 한다. */
class KiwoomReadException(message: String, val authFailed: Boolean = false, cause: Throwable? = null) : RuntimeException(message, cause)

/** 주문(취소)을 보낸 결과. 응답이 분명하지 않으면 절대 실패로 단정하지 않는다. */
sealed interface SendResult {
    data class Accepted(val orderNo: String) : SendResult
    /** throttled: 요청이 많아 받지 않은 것이 확실함 (HTTP 429와 키움 오류 코드 1700~1702) */
    data class Rejected(val message: String, val authFailed: Boolean, val throttled: Boolean = false) : SendResult
    /** 연결조차 되지 않아 증권사에 닿지 않은 것이 확실함 */
    data class NotSent(val message: String) : SendResult
    data class Unknown(val message: String) : SendResult
}

/**
 * 키움 계좌 조회와 주문. (document/키움 REST API 문서.pdf, 키움 공식 저장소의 API 명세 기준)
 *
 * 공용 RestTemplate은 429와 503 응답을 자동으로 다시 보낸다. 주문이 두 번 나가지 않도록 자동 재시도가 없는 연결을 따로 쓴다.
 */
@Component
class KiwoomTradeClient(
    private val json: ObjectMapper,
    @Value("\${api.kiwoom.base-url}") private val liveUrl: String,
    @Value("\${api.kiwoom.mock-base-url}") private val mockUrl: String,
    @Value("\${ats.autotrade.kiwoom-interval-ms:1100}") private val intervalMs: Long,
    @Value("\${ats.autotrade.kiwoom-timeout-ms:10000}") timeoutMs: Long,
) {
    private val http = RestTemplate(
        HttpComponentsClientHttpRequestFactory(
            HttpClients.custom()
                .setConnectionManager(
                    PoolingHttpClientConnectionManagerBuilder.create()
                        .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(3)).build())
                        .build()
                )
                .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(Timeout.ofMilliseconds(timeoutMs)).build())
                .setConnectionReuseStrategy { _, _, _ -> false } // 끊긴 연결을 다시 써서 결과를 모르게 되는 일을 줄인다
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .build()
        )
    ).apply {
        errorHandler = object : DefaultResponseErrorHandler() {
            override fun hasError(response: org.springframework.http.client.ClientHttpResponse) = false // 상태 코드는 직접 판단한다
        }
    }
    private val nextCallAt = HashMap<String, Long>()

    /** kt00001 예수금상세현황. 미수가 생기지 않게 증거금 100% 기준 주문가능금액을 쓴다. */
    fun deposit(session: KiwoomSession): KiwoomDeposit {
        val body = read(session, "kt00001", mapOf("qry_tp" to "2")).single()
        return KiwoomDeposit(
            deposit = body.long("entr"),
            orderable = minOf(body.long("ord_alow_amt"), body.long("100stk_ord_alow_amt")),
        )
    }

    /** ka00001 계좌번호조회. 이 앱 키에 연결된 실제 계좌번호 10자리 (뒤 2자리는 계좌 종류) */
    fun accountNumber(session: KiwoomSession): String = read(session, "ka00001", emptyMap()).first().text("acctNo")

    /** kt00018 계좌평가잔고내역 */
    fun balance(session: KiwoomSession): KiwoomBalance {
        val pages = read(session, "kt00018", mapOf("qry_tp" to "1", "dmst_stex_tp" to "KRX"))
        val rows = pages.flatMap { it.rows("acnt_evlt_remn_indv_tot") }
        // 신용, 대출 잔고는 매도 방법이 달라서 팔 수 있는 수량에 넣지 않는다.
        val holdings = rows.groupBy { stockCode(it.text("stk_cd")) }.map { (code, items) ->
            KiwoomHolding(
                stockCode = code,
                stockName = items.first().text("stk_nm"),
                qty = items.sumOf { it.long("rmnd_qty") },
                availableQty = items.filter { it.path("crd_tp").asText().trim() in CASH_CREDIT_TYPES }.sumOf { it.long("trde_able_qty") },
                currentPrice = items.first().long("cur_prc").let(Math::abs).toBigDecimal(),
                purchaseAmount = items.sumOf { it.long("pur_amt") },
                evalAmount = items.sumOf { it.long("evlt_amt") },
                profit = items.sumOf { it.long("evltv_prft") },
            )
        }.filter { it.qty > 0 }
        val total = pages.first()
        return KiwoomBalance(
            total.long("tot_pur_amt"), total.long("tot_evlt_amt"), total.long("tot_evlt_pl"),
            total.text("tot_prft_rt").toBigDecimalOrNull() ?: BigDecimal.ZERO, total.long("prsm_dpst_aset_amt"), holdings,
        )
    }

    /** kt00007 계좌별주문체결내역상세. 직접 낸 주문까지 그날의 주문과 체결을 모두 가져온다. */
    fun orders(session: KiwoomSession, date: LocalDate): List<KiwoomOrderRow> = read(
        session, "kt00007",
        mapOf(
            "ord_dt" to date.format(DateTimeFormatter.BASIC_ISO_DATE), "qry_tp" to "1", "stk_bond_tp" to "1",
            "sell_tp" to "0", "stk_cd" to "", "fr_ord_no" to "", "dmst_stex_tp" to "%",
        ),
    ).flatMap { it.rows("acnt_ord_cntr_prps_dtl") }.map { row ->
        val kind = row.path("io_tp_nm").asText().trim()
        val originalNo = orderNo(row.path("ori_ord").asText()).ifEmpty { null }
        val change = row.path("mdfy_cncl").asText().trim()
        KiwoomOrderRow(
            orderNo = orderNo(row.text("ord_no")),
            originalNo = originalNo,
            stockCode = stockCode(row.text("stk_cd")),
            stockName = row.path("stk_nm").asText().trim(),
            side = if ("매수" in kind) Side.BUY else if ("매도" in kind) Side.SELL else null,
            kind = listOf(kind, row.path("trde_tp").asText().trim(), change).filter { it.isNotEmpty() }.joinToString(" · "),
            time = runCatching { LocalTime.parse(row.path("ord_tm").asText().trim()) }.getOrNull(),
            qty = row.long("ord_qty"),
            price = row.long("ord_uv").toBigDecimal(),
            filledQty = row.long("cntr_qty"),
            filledPrice = row.long("cntr_uv").toBigDecimal(),
            remainingQty = row.long("ord_remnq"),
            cancel = originalNo != null && ("취소" in change || "취소" in kind),
            confirmedQty = row.path("cnfm_qty").asText().trim().toLongOrNull() ?: 0,
        )
    }

    /**
     * kt10000 매수, kt10001 매도. 한 번만 보내고 다시 시도하지 않는다.
     * problem은 호출 간격을 기다린 뒤 보내기 바로 전에 부른다. 이유를 돌려주면 보내지 않는다.
     */
    fun order(session: KiwoomSession, side: Side, stockCode: String, qty: Long, price: BigDecimal, type: OrderType, problem: () -> String?): SendResult = send(
        session, if (side == Side.BUY) "kt10000" else "kt10001",
        mapOf(
            "dmst_stex_tp" to "KRX", "stk_cd" to stockCode, "ord_qty" to qty.toString(),
            "ord_uv" to if (type == OrderType.LIMIT) price.toBigIntegerExact().toString() else "",
            "trde_tp" to if (type == OrderType.LIMIT) "0" else "3", "cond_uv" to "",
        ),
        problem,
    )

    /** kt10003 취소. 남은 수량을 모두 취소한다. */
    fun cancel(session: KiwoomSession, orderNo: String, stockCode: String): SendResult = send(
        session, "kt10003",
        mapOf("dmst_stex_tp" to "KRX", "orig_ord_no" to orderNo.padStart(7, '0'), "stk_cd" to stockCode, "cncl_qty" to "0"),
    )

    private fun send(session: KiwoomSession, apiId: String, body: Map<String, String>, problem: () -> String? = { null }): SendResult {
        waitTurn(session, apiId)
        problem()?.let { return SendResult.NotSent(it) }
        val response = try {
            post(session, apiId, "/api/dostk/ordr", body)
        } catch (e: ResourceAccessException) {
            val notConnected = generateSequence<Throwable>(e) { it.cause }.any {
                it is ConnectException || it is ConnectTimeoutException || it is UnknownHostException || it is SSLHandshakeException
            }
            return if (notConnected) SendResult.NotSent("키움 서버에 연결하지 못했습니다.")
            else SendResult.Unknown("키움 응답을 받지 못했습니다. (${e.mostSpecificCause.javaClass.simpleName})")
        } catch (e: Exception) {
            return SendResult.Unknown("키움 응답을 처리하지 못했습니다. (${e.javaClass.simpleName})")
        }
        val status = response.statusCode.value()
        val node = parse(response)
        val code = node?.returnCode()
        val message = node?.path("return_msg")?.asText().orEmpty().trim()
        return when {
            status in 200..299 && code == 0 -> {
                val number = orderNo(node.path("ord_no").asText())
                if (number.isEmpty()) SendResult.Unknown("접수 응답에 주문번호가 없습니다.") else SendResult.Accepted(number)
            }
            // 응답 본문에 오류 코드가 있거나 요청 자체가 거절된 4xx만 거부로 본다. 시간 초과(408)와 5xx는 접수됐을 수 있다.
            status in 200..299 && code != null -> SendResult.Rejected("키움 거부: $message", authFailed(code, message))
            status in 400..499 && status != 408 -> SendResult.Rejected(
                "키움 거부(HTTP $status): $message", status == 401 || authFailed(code, message), throttled = status == 429 && hasCode(THROTTLE_CODES, code, message),
            )
            else -> SendResult.Unknown("키움 응답이 분명하지 않습니다. (HTTP $status)")
        }
    }

    private fun read(session: KiwoomSession, apiId: String, body: Map<String, String>): List<JsonNode> {
        val pages = mutableListOf<JsonNode>()
        var nextKey: String? = null
        repeat(MAX_PAGES) {
            val response = try {
                waitTurn(session, apiId)
                post(session, apiId, "/api/dostk/acnt", body, nextKey)
            } catch (e: Exception) {
                throw KiwoomReadException("키움 조회($apiId)에 실패했습니다. (${e.javaClass.simpleName})", cause = e)
            }
            val node = parse(response)
            val code = node?.returnCode()
            if (!response.statusCode.is2xxSuccessful || code != 0) {
                val message = node?.path("return_msg")?.asText().orEmpty()
                throw KiwoomReadException(
                    "키움 조회($apiId)가 거절되었습니다. (HTTP ${response.statusCode.value()}) $message".trim(),
                    authFailed = response.statusCode.value() == 401 || authFailed(code, message),
                )
            }
            pages.add(node!!)
            nextKey = response.headers.getFirst("next-key")?.takeIf { response.headers.getFirst("cont-yn").equals("Y", ignoreCase = true) }
            if (nextKey.isNullOrBlank()) return pages
        }
        throw KiwoomReadException("키움 조회($apiId) 결과가 ${MAX_PAGES}쪽을 넘어 다 가져오지 못했습니다.")
    }

    private fun post(session: KiwoomSession, apiId: String, path: String, body: Map<String, String>, nextKey: String? = null): ResponseEntity<String> {
        val headers = HttpHeaders().apply {
            contentType = MediaType("application", "json", Charsets.UTF_8)
            setBearerAuth(session.token)
            set("api-id", apiId)
            set("cont-yn", if (nextKey == null) "N" else "Y")
            set("next-key", nextKey.orEmpty())
        }
        val base = if (session.virtual) mockUrl else liveUrl
        return http.exchange(URI.create(base + path), HttpMethod.POST, HttpEntity(json.writeValueAsString(body), headers), String::class.java)
    }

    /** 같은 조회나 주문을 짧은 시간에 몰아 부르지 않는다. */
    private fun waitTurn(session: KiwoomSession, apiId: String) {
        val key = "${session.virtual}:$apiId"
        val wait = synchronized(nextCallAt) {
            val now = System.nanoTime() / 1_000_000
            val at = maxOf(now, nextCallAt[key] ?: now)
            nextCallAt[key] = at + intervalMs
            at - now
        }
        if (wait > 0) Thread.sleep(wait)
    }

    private fun parse(response: ResponseEntity<String>): JsonNode? =
        runCatching { json.readTree(response.body) }.getOrNull()?.takeIf { it.isObject }

    private fun JsonNode.returnCode(): Int? = path("return_code").asText().trim().toIntOrNull()

    // 키움은 큰 분류 코드(3 등)만 return_code에 넣고 자세한 코드는 "[8005:...]"처럼 메시지에 넣기도 한다.
    private fun hasCode(codes: Set<Int>, code: Int?, message: String): Boolean =
        code in codes || EMBEDDED_CODE.find(message)?.groupValues?.get(1)?.toInt() in codes

    private fun authFailed(code: Int?, message: String): Boolean = hasCode(AUTH_CODES, code, message)

    /** 필요한 칸이 없거나 숫자가 아니면 0으로 넘기지 않고 멈춘다. */
    private fun JsonNode.long(field: String): Long = text(field).toBigDecimalOrNull()?.toLong()
        ?: throw KiwoomReadException("키움 응답의 $field 값을 읽지 못했습니다.")

    private fun JsonNode.text(field: String): String = path(field).asText().trim().ifEmpty {
        throw KiwoomReadException("키움 응답에 $field 값이 없습니다.")
    }

    private fun JsonNode.rows(field: String): List<JsonNode> = path(field).let { if (it.isArray) it.toList() else emptyList() }

    private fun orderNo(value: String) = value.trim().trimStart('0')

    // "A005930"처럼 앞에 종류 한 글자가 붙어 온다.
    private fun stockCode(value: String) = if (value.length == 7) value.drop(1) else value

    companion object {
        private const val MAX_PAGES = 20
        private val CASH_CREDIT_TYPES = setOf("", "00")
        private val AUTH_CODES = setOf(8005, 8031, 8103)
        private val THROTTLE_CODES = setOf(1700, 1701, 1702)
        private val EMBEDDED_CODE = Regex("""\[(\d{3,5})[:\]]""")
    }
}
