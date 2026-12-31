package com.ats.server.token

import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.account.dto.AccountUpdateReq
import com.ats.server.domain.account.service.AccountService
import com.ats.server.domain.member.entity.Member
import com.ats.server.domain.member.repository.MemberRepository
import com.ats.server.domain.sysconfig.entity.SysConfig
import com.ats.server.domain.sysconfig.repository.SysConfigRepository
import com.ats.server.domain.token.dto.TokenFindReq
import com.ats.server.domain.token.entity.Token
import com.ats.server.domain.token.repository.TokenRepository
import com.ats.server.domain.token.service.AccountTokenService
import com.ats.server.domain.token.service.TokenService
import com.ats.server.global.migration.TokenMigration
import com.ats.server.infra.kis.client.KisClient
import com.ats.server.infra.kis.dto.KisApiResult
import com.ats.server.infra.kiwoom.client.KiwoomClient
import com.ats.server.infra.kiwoom.dto.KiwoomApiResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@SpringBootTest
class TokenServiceTest @Autowired constructor(
    private val tokenService: TokenService,
    private val tokens: TokenRepository,
    private val configs: SysConfigRepository,
    private val members: MemberRepository,
    private val accounts: MemberAccountRepository,
    private val accountService: AccountService,
    private val accountTokens: AccountTokenService,
    private val migration: TokenMigration,
    private val jdbc: JdbcTemplate,
) {
    @MockitoBean lateinit var kis: KisClient
    @MockitoBean lateinit var kiwoom: KiwoomClient

    private val tomorrow = LocalDateTime.now().plusDays(1)

    @BeforeEach
    fun setUp() {
        configs.saveAll(
            listOf("KIS", "KIWOOM").flatMap {
                listOf(SysConfig("MAIN_${it}_APP_KEY", "$it-key", null), SysConfig("MAIN_${it}_APP_SECRET", "$it-secret", null))
            }
        )
        `when`(kis.issueToken("KIS-key", "KIS-secret")).thenReturn(
            KisApiResult("""{"access_token":"new-kis","token_type":"Bearer","access_token_token_expired":"2099-01-01 00:00:00"}""", false, null)
        )
        `when`(kiwoom.issueToken("KIWOOM-key", "KIWOOM-secret")).thenReturn(
            KiwoomApiResult("""{"token":"new-kiwoom","expires_dt":"20990101000000"}""", false, null)
        )
        // 회원 계좌는 모의투자인지 함께 넘긴다
        for (key in listOf("KIWOOM-key", "other-key")) {
            `when`(kiwoom.issueToken(key, "KIWOOM-secret", false)).thenReturn(
                KiwoomApiResult("""{"token":"token-of-$key","expires_dt":"20990101000000"}""", false, null)
            )
        }
    }

    @AfterEach
    fun cleanUp() {
        tokens.deleteAll(); accounts.deleteAll(); members.deleteAll(); configs.deleteAll()
    }

    private fun save(value: String, api: String, expires: LocalDateTime = tomorrow, member: String? = null) =
        tokens.saveAndFlush(Token(token = value, tokenType = "Bearer", expiredDt = expires, apiName = api, memberId = member))

    @Test
    fun `키움 토큰이 더 최근이어도 한투 요청에는 한투 토큰을 준다`() {
        save("kis", "KIS")
        Thread.sleep(5)
        save("kiwoom", "KIWOOM")

        assertEquals("kis", tokenService.getValidToken(TokenFindReq(null, "KIS")).token)
        assertEquals("kiwoom", tokenService.getValidToken(TokenFindReq(null, "KIWOOM")).token)
        verifyNoInteractions(kis, kiwoom)
    }

    @Test
    fun `키움 토큰만 있으면 한투 토큰을 새로 발급하고 키움 토큰은 그대로 둔다`() {
        save("kiwoom", "KIWOOM")

        assertEquals("new-kis", tokenService.getValidToken(TokenFindReq(null, "KIS")).token)
        assertEquals(setOf("kiwoom", "new-kis"), tokens.findAll().map { it.token }.toSet())
    }

    @Test
    fun `회원 토큰은 시스템 수집에 쓰지 않는다`() {
        save("member-kis", "KIS", member = "7")

        assertEquals("new-kis", tokenService.getValidToken(TokenFindReq(null, "KIS")).token)
    }

    @Test
    fun `만료가 가까운 한투 토큰을 바꿀 때 키움을 부르지 않는다`() {
        save("old-kis", "KIS", LocalDateTime.now().plusMinutes(10))

        assertEquals("new-kis", tokenService.getValidToken(TokenFindReq(null, "KIS")).token)
        assertEquals(listOf("new-kis"), tokens.findAll().map { it.token })
        verifyNoInteractions(kiwoom)
    }

    @Test
    fun `폐기는 토큰을 발급한 증권사로 보낸다`() {
        tokenService.revokeToken(save("a", "KIS"))
        verify(kis).revokeToken("KIS-key", "KIS-secret", "a")
        verifyNoInteractions(kiwoom)

        tokenService.revokeToken(save("b", "KIWOOM"))
        verify(kiwoom).revokeToken("KIWOOM-key", "KIWOOM-secret", "b")
    }

    private fun account(key: String, number: String = "1", member: Member = members.save(Member(email = "m@test.dev", password = "x", name = "m"))) =
        accounts.save(MemberAccount(member = member, accountNum = number, accountName = null, apiKey = key, secretKey = "KIWOOM-secret"))

    @Test
    fun `회원 키로 키움 토큰을 발급한다`() {
        val account = account("KIWOOM-key")
        val memberId = account.member.memberId.toString()

        assertEquals("token-of-KIWOOM-key", tokenService.getValidToken(TokenFindReq(memberId, "KIWOOM")).token)
        assertEquals(memberId, tokens.findAll().single().memberId)
        assertEquals(account.memberAccountId, tokens.findAll().single().accountId)
    }

    @Test
    fun `계좌의 키를 바꾸면 바꾸기 전 토큰을 쓰지 않는다`() {
        val account = account("KIWOOM-key")
        val memberId = account.member.memberId!!
        assertEquals("token-of-KIWOOM-key", tokenService.getValidToken(TokenFindReq("$memberId", "KIWOOM")).token)

        accountService.updateAccount(memberId, account.memberAccountId!!, AccountUpdateReq(apiKey = "other-key"))

        assertEquals("token-of-other-key", tokenService.getValidToken(TokenFindReq("$memberId", "KIWOOM")).token)
        assertEquals(listOf("token-of-other-key"), tokens.findAll().map { it.token })
        verify(kiwoom).revokeToken("KIWOOM-key", "KIWOOM-secret", "token-of-KIWOOM-key", false)
    }

    @Test
    fun `계좌를 바꾸면 이전 계좌의 토큰을 쓰지 않는다`() {
        val first = account("KIWOOM-key")
        val memberId = first.member.memberId!!
        tokenService.getValidToken(TokenFindReq("$memberId", "KIWOOM"))
        accountService.deleteAccount(memberId, first.memberAccountId!!)
        account("other-key", "2", first.member)

        assertEquals("token-of-other-key", tokenService.getValidToken(TokenFindReq("$memberId", "KIWOOM")).token)
    }

    @Test
    fun `한 회원의 두 계좌는 토큰을 나눠 쓰지 않는다`() {
        val first = account("KIWOOM-key")
        val second = account("other-key", "2", first.member)
        assertEquals("token-of-KIWOOM-key", accountTokens.get(first.memberAccountId!!).token)
        assertEquals("token-of-other-key", accountTokens.get(second.memberAccountId!!).token)
        assertEquals("token-of-KIWOOM-key", accountTokens.get(first.memberAccountId!!).token)
        assertEquals(2, tokens.count())
    }

    @Test
    fun `계좌를 구분하지 않던 예전 회원 토큰은 쓰지 않는다`() {
        val account = account("KIWOOM-key")
        save("legacy", "KIWOOM", member = account.member.memberId.toString())
        assertEquals("token-of-KIWOOM-key", accountTokens.get(account.memberAccountId!!).token)
    }

    private fun rawTokens() = jdbc.queryForList("select token from token order by token_id", String::class.java)

    @Test
    fun `토큰은 암호화해 저장하고, 평문은 옮길 수 있고, 되돌릴 수 있다`() {
        save("kis", "KIS")
        assertTrue(rawTokens().single()!!.startsWith("enc:v1:"))

        jdbc.update("update token set token = 'plain-kis'")
        assertEquals("plain-kis", tokenService.getValidToken(TokenFindReq(null, "KIS")).token)
        migration.migrate("encrypt")
        assertTrue(rawTokens().single()!!.startsWith("enc:v1:"))
        val once = rawTokens()
        migration.migrate("encrypt")
        assertEquals(once, rawTokens())
        assertEquals("plain-kis", tokenService.getValidToken(TokenFindReq(null, "KIS")).token)

        // 이전 버전은 계좌를 구분하지 못하므로 계좌 토큰은 지우고 시스템 토큰만 평문으로 돌린다
        accountTokens.get(account("KIWOOM-key").memberAccountId!!)
        migration.migrate("decrypt")
        assertEquals(listOf("plain-kis"), rawTokens())
    }

    @Test
    fun `증권사 이름이 없거나 모르는 값이면 거절한다`() {
        assertThrows<IllegalArgumentException> { tokenService.getValidToken(TokenFindReq(null, null)) }
        assertThrows<IllegalArgumentException> { tokenService.getValidToken(TokenFindReq(null, "OTHER")) }
    }
}
