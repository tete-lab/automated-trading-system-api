package com.ats.server.trade

import com.ats.server.domain.trade.entity.*
import com.ats.server.domain.trade.service.TradeControlService
import com.ats.server.support.TradeFixture.Companion.TRADE_DATE
import jakarta.persistence.EntityManagerFactory
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.orm.jpa.EntityManagerHolder
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 실제 HTTP 요청을 동시에 보내, 겹친 요청이 서로의 결과를 지우지 않는지 확인한다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TradeConcurrencyTest : TradeTestBase() {
    @LocalServerPort var port = 0
    @Autowired lateinit var controls: TradeControlService
    @Autowired lateinit var factory: EntityManagerFactory
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val base get() = "/api/v1/trade/accounts/$accountId"

    private fun send(method: String, path: String, token: String, body: Any? = null): CompletableFuture<Int> = http.sendAsync(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Authorization", "Bearer $token").header("Content-Type", "application/json")
            .method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
        HttpResponse.BodyHandlers.discarding(),
    ).thenApply { it.statusCode() }

    /** 정지와 다른 변경들을 동시에 보내고, 정지가 사라진 횟수를 센다. */
    private fun lostStops(token: String, other: (Int) -> CompletableFuture<Int>): Int = (1..ROUNDS).count { round ->
        mode(TradeMode.MOCK)
        // 앞 요청이 잠근 동안 정지와 뒤 요청들이 함께 기다리게 한다
        val first = other(round)
        val stop = send("POST", "$base/stop", token)
        val rest = List(3) { other(round) }
        assertEquals(List(5) { 200 }, (rest + first + stop).map { it.join() })
        !settings.findById(accountId).get().stopped
    }

    @Test
    fun `설정 저장과 겹쳐도 즉시 정지는 사라지지 않는다`() {
        val token = login()
        @Suppress("UNCHECKED_CAST")
        val setting = json.convertValue(call("GET", base, token).second["setting"], Map::class.java) as Map<String, Any>
        // 값이 그대로면 DB에 쓰지 않으므로 요청마다 다른 값을 저장한다
        val count = AtomicInteger()
        assertEquals(0, lostStops(token) { send("PUT", "$base/setting", token, setting + ("dailyOrderCount" to 11 + count.incrementAndGet() % 7)) })
    }

    @Test
    fun `모드 변경과 겹쳐도 즉시 정지는 사라지지 않는다`() {
        val token = login()
        assertEquals(0, lostStops(token) { send("POST", "$base/mode", token, mapOf("mode" to if (it % 2 == 0) "DRY_RUN" else "MOCK")) })
    }

    @Test
    fun `같은 키움 주문을 두 확인 필요 주문에 동시에 연결할 수 없다`() {
        val token = login()
        mode(TradeMode.MOCK)
        fake.prices[GOLD] = 1_000
        repeat(LINK_ROUNDS) { round ->
            orders.deleteAll(); fake.orders.clear()
            // 낸 시각이 30분 달라 자동으로는 맞춰지지 않는다
            val unknown = (1..2).map { unknown("$round-$it") }
            val number = fake.manual(GOLD, "매수", 1, clock.now.minusMinutes(30)).no
            val answers = unknown.map { send("POST", "$base/orders/${it.id}/link", token, mapOf("orderNo" to number)) }.map { it.join() }
            assertEquals(listOf(200, 400), answers.sorted())
            assertEquals(1, orders.findAll().count { it.brokerOrderNo == number })
        }
    }

    @Test
    fun `요청이 옛 값을 들고 있어도 잠근 뒤에는 최신 값을 읽는다`() {
        mode(TradeMode.MOCK)
        val memberId = account.member.memberId!!
        // open-in-view가 켜진 요청처럼, 먼저 읽은 설정을 계속 들고 있게 한다
        val manager = factory.createEntityManager()
        TransactionSynchronizationManager.bindResource(factory, EntityManagerHolder(manager))
        try {
            assertEquals(false, settings.findById(accountId).get().stopped)
            thread { controls.stop(memberId, accountId) }.join()
            controls.changeMode(memberId, accountId, TradeMode.DRY_RUN, null)
        } finally {
            TransactionSynchronizationManager.unbindResource(factory)
            manager.close()
        }
        val saved = settings.findById(accountId).get()
        assertEquals(TradeMode.DRY_RUN, saved.mode)
        assertTrue(saved.stopped)
    }

    private fun unknown(key: String) = orders.save(
        TradeOrder(
            accountId = accountId, mode = TradeMode.MOCK, signalId = 0, idempotencyKey = "link-$key", stockCode = GOLD, stockName = "골든전자", side = Side.BUY, orderType = OrderType.LIMIT,
            qty = 1, price = 1_000.toBigDecimal(), reason = "", status = OrderStatus.UNKNOWN, orderDate = TRADE_DATE, requestedAt = clock.now, updatedAt = clock.now,
        )
    )

    companion object {
        private const val ROUNDS = 60
        private const val LINK_ROUNDS = 10
    }
}
