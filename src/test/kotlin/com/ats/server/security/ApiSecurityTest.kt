package com.ats.server.security

import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.member.entity.Member
import com.ats.server.domain.member.repository.MemberRepository
import com.ats.server.domain.sysconfig.entity.SysConfig
import com.ats.server.domain.sysconfig.repository.SysConfigRepository
import com.ats.server.domain.token.entity.Token
import com.ats.server.domain.token.repository.TokenRepository
import com.ats.server.global.security.isPasswordHash
import com.fasterxml.jackson.databind.ObjectMapper
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@SpringBootTest
@AutoConfigureMockMvc
class ApiSecurityTest @Autowired constructor(
    private val mvc: MockMvc,
    private val json: ObjectMapper,
    private val members: MemberRepository,
    private val accounts: MemberAccountRepository,
    private val configs: SysConfigRepository,
    private val tokens: TokenRepository,
    private val encoder: PasswordEncoder,
    private val jdbc: JdbcTemplate,
) {
    private val password = "correct-horse-1"

    @BeforeEach
    fun setUp() {
        members.save(Member(email = "admin@test.dev", password = encoder.encode(password), name = "관리자", role = "ADMIN"))
        members.save(Member(email = "a@test.dev", password = encoder.encode(password), name = "a"))
        members.save(Member(email = "b@test.dev", password = password, name = "b")) // 예전 평문
    }

    @AfterEach
    fun cleanUp() {
        accounts.deleteAll(); members.deleteAll(); configs.deleteAll(); tokens.deleteAll()
    }

    private fun call(method: String, path: String, token: String? = null, body: Any? = null) =
        mvc.perform(request(HttpMethod.valueOf(method), path).with(token, body))

    private fun MockHttpServletRequestBuilder.with(token: String?, body: Any?) = apply {
        token?.let { header("Authorization", "Bearer $it") }
        body?.let { contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(it)) }
    }

    private fun login(email: String): String {
        val body = call("POST", "/api/v1/auth/login", body = mapOf("email" to email, "password" to password))
            .andExpect(status().isOk).andReturn().response.contentAsString
        return json.readTree(body)["accessToken"].asText()
    }

    private fun createAccount(token: String): Long =
        call("POST", "/api/v1/accounts", token, mapOf("accountNum" to "111", "accountName" to "x", "apiKey" to "my-app-key", "secretKey" to "my-secret"))
            .andExpect(status().isCreated).andReturn().response.contentAsString.toLong()

    @ParameterizedTest
    @CsvSource(
        "GET,/api/v1/sys-config", "GET,/api/v1/sys-config/MAIN_KIS_APP_KEY", "DELETE,/api/v1/sys-config/X",
        "POST,/api/v1/token/validToken", "POST,/api/admin/sync/run-manual", "POST,/api/admin/sync/mail-manual",
        "POST,/api/v1/sync/fetch/kis/daily-all", "GET,/api/v1/api-logs", "GET,/api/v1/members/1", "POST,/api/v1/members",
        "GET,/api/v1/accounts", "GET,/api/v1/stocks", "GET,/api/v1/stock-daily/latest-date", "DELETE,/api/v1/stocks/005930",
        "GET,/api/stock/financial-ratio/005930", "GET,/v3/api-docs", "GET,/swagger-ui/index.html", "GET,/no-such-page",
    )
    fun `로그인하지 않으면 거절한다`(method: String, path: String) {
        call(method, path).andExpect(status().isUnauthorized)
        call(method, path, token = "not-a-token").andExpect(status().isUnauthorized)
    }

    @ParameterizedTest
    @CsvSource(
        "GET,/api/v1/sys-config", "POST,/api/v1/token/validToken", "POST,/api/admin/sync/run-manual",
        "POST,/api/v1/sync/fetch/kis/daily-all", "GET,/api/v1/api-logs", "POST,/api/v1/members",
        "DELETE,/api/v1/stocks/005930", "POST,/api/v1/stock-daily", "POST,/api/stock/financial-ratio",
    )
    fun `일반 회원은 관리자 기능을 쓸 수 없다`(method: String, path: String) {
        call(method, path, login("a@test.dev"), emptyMap<String, String>()).andExpect(status().isForbidden)
    }

    @Test
    fun `로그인하면 조회할 수 있다`() {
        val token = login("a@test.dev")
        call("GET", "/api/v1/stocks", token).andExpect(status().isOk)
        call("GET", "/api/v1/stock-daily/latest-date", token).andExpect(status().isOk)
        call("GET", "/api/v1/auth/me", token).andExpect(jsonPath("$.email").value("a@test.dev"))
            .andExpect(jsonPath("$.password").doesNotExist())
    }

    @Test
    fun `평문으로 저장된 회원도 로그인되고 비밀번호가 해시로 바뀐다`() {
        login("b@test.dev")
        assertTrue(isPasswordHash(members.findByEmail("b@test.dev")!!.password))
        login("b@test.dev")
    }

    @Test
    fun `비밀번호를 여러 번 틀리면 잠시 막는다`() {
        val wrong = mapOf("email" to "a@test.dev", "password" to "wrong")
        repeat(5) { call("POST", "/api/v1/auth/login", body = wrong).andExpect(status().isUnauthorized) }
        call("POST", "/api/v1/auth/login", body = mapOf("email" to "a@test.dev", "password" to password))
            .andExpect(status().isTooManyRequests)
    }

    @Test
    fun `72바이트가 넘는 예전 평문 비밀번호로도 로그인된다`() {
        val long = "비밀번호".repeat(20)
        members.save(Member(email = "long@test.dev", password = long, name = "long"))
        repeat(2) {
            call("POST", "/api/v1/auth/login", body = mapOf("email" to "long@test.dev", "password" to long)).andExpect(status().isOk)
        }
        assertTrue(isPasswordHash(members.findByEmail("long@test.dev")!!.password))
    }

    @Test
    fun `암호문 표시로 시작하는 키는 저장하지 않는다`() {
        val token = login("a@test.dev")
        val id = createAccount(token)
        val fake = " enc:v1:broken"
        call("POST", "/api/v1/accounts", token, mapOf("accountNum" to "2", "apiKey" to fake)).andExpect(status().isBadRequest)
        call("PUT", "/api/v1/accounts/$id", token, mapOf("secretKey" to fake)).andExpect(status().isBadRequest)
        call("GET", "/api/v1/accounts", token).andExpect(status().isOk).andExpect(jsonPath("$.length()").value(1))

        val admin = login("admin@test.dev")
        call("POST", "/api/v1/sys-config", admin, mapOf("configCode" to "KRX_API_KEY", "configValue" to fake)).andExpect(status().isBadRequest)
    }

    @Test
    fun `탈퇴한 회원의 토큰은 바로 막힌다`() {
        val token = login("a@test.dev")
        members.delete(members.findByEmail("a@test.dev")!!)
        call("GET", "/api/v1/stocks", token).andExpect(status().isUnauthorized)
    }

    @Test
    fun `남의 계좌는 보거나 바꿀 수 없다`() {
        val owner = login("a@test.dev")
        val other = login("b@test.dev")
        val id = createAccount(owner)

        call("GET", "/api/v1/accounts", owner).andExpect(jsonPath("$.length()").value(1))
        call("GET", "/api/v1/accounts", other).andExpect(jsonPath("$.length()").value(0))
        call("PUT", "/api/v1/accounts/$id", other, mapOf("accountName" to "hack")).andExpect(status().isNotFound)
        call("DELETE", "/api/v1/accounts/$id", other).andExpect(status().isNotFound)
        val ownerId = members.findByEmail("a@test.dev")!!.memberId
        call("GET", "/api/v1/members/$ownerId", other).andExpect(status().isForbidden)
        call("GET", "/api/v1/members/$ownerId", owner).andExpect(status().isOk)
    }

    @Test
    fun `계좌 키는 암호화해 저장하고 응답에 넣지 않는다`() {
        val token = login("a@test.dev")
        val id = createAccount(token)

        val stored = jdbc.queryForMap("select api_key, secret_key from member_account where member_account_id = ?", id)
        assertTrue(stored.values.all { it.toString().startsWith("enc:v1:") })
        assertEquals("my-app-key", accounts.findById(id).get().apiKey)

        call("GET", "/api/v1/accounts", token)
            .andExpect(jsonPath("$[0].hasApiKey").value(true))
            .andExpect(content().string(not(containsString("my-app-key"))))
            .andExpect(content().string(not(containsString("my-secret"))))
        // 키를 비운 채 이름만 바꿔도 키는 남는다.
        call("PUT", "/api/v1/accounts/$id", token, mapOf("accountName" to "새 이름", "apiKey" to "")).andExpect(status().isOk)
        assertEquals("my-app-key", accounts.findById(id).get().apiKey)
    }

    @Test
    fun `관리자에게도 앱 키와 토큰 값은 보여주지 않는다`() {
        val admin = login("admin@test.dev")
        configs.save(SysConfig("MAIN_KIS_APP_KEY", "legacy-plain-key", null))
        configs.save(SysConfig("MAX_BUY_LIMIT", "1000", null))
        tokens.save(Token(token = "live-token", tokenType = "Bearer", expiredDt = LocalDateTime.now().plusDays(1), apiName = "KIS"))

        call("GET", "/api/v1/sys-config", admin).andExpect(status().isOk)
            .andExpect(content().string(not(containsString("legacy-plain-key"))))
            .andExpect(content().string(containsString("1000")))
        call("GET", "/api/v1/sys-config/MAIN_KIS_APP_KEY", admin)
            .andExpect(jsonPath("$.configValue").isEmpty).andExpect(jsonPath("$.hasValue").value(true))
        call("POST", "/api/v1/token/validToken", admin, mapOf("apiName" to "KIS")).andExpect(status().isOk)
            .andExpect(content().string(not(containsString("live-token"))))
    }
}
