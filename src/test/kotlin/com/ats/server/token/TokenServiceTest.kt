package com.ats.server.token

import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.member.entity.Member
import com.ats.server.domain.member.repository.MemberRepository
import com.ats.server.domain.sysconfig.entity.SysConfig
import com.ats.server.domain.sysconfig.repository.SysConfigRepository
import com.ats.server.domain.token.dto.TokenFindReq
import com.ats.server.domain.token.entity.Token
import com.ats.server.domain.token.repository.TokenRepository
import com.ats.server.domain.token.service.TokenService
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
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.LocalDateTime
import kotlin.test.assertEquals

@SpringBootTest
class TokenServiceTest @Autowired constructor(
    private val tokenService: TokenService,
    private val tokens: TokenRepository,
    private val configs: SysConfigRepository,
    private val members: MemberRepository,
    private val accounts: MemberAccountRepository,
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

    @Test
    fun `회원 키로 키움 토큰을 발급한다`() {
        val member = members.save(Member(email = "m@test.dev", password = "x", name = "m"))
        accounts.save(MemberAccount(member = member, accountNum = "1", accountName = null, apiKey = "KIWOOM-key", secretKey = "KIWOOM-secret"))

        val token = tokenService.getValidToken(TokenFindReq(member.memberId.toString(), "KIWOOM"))

        assertEquals("new-kiwoom", token.token)
        assertEquals(member.memberId.toString(), tokens.findAll().single().memberId)
    }

    @Test
    fun `증권사 이름이 없거나 모르는 값이면 거절한다`() {
        assertThrows<IllegalArgumentException> { tokenService.getValidToken(TokenFindReq(null, null)) }
        assertThrows<IllegalArgumentException> { tokenService.getValidToken(TokenFindReq(null, "OTHER")) }
    }
}
