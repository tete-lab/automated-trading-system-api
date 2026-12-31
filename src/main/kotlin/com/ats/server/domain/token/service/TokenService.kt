package com.ats.server.domain.token.service

import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.sysconfig.service.SysConfigService
import com.ats.server.domain.token.dto.TokenFindReq
import com.ats.server.domain.token.dto.TokenRes
import com.ats.server.domain.token.entity.Token
import com.ats.server.domain.token.repository.TokenRepository
import com.ats.server.global.error.BadRequestException
import com.ats.server.infra.kis.client.KisClient
import com.ats.server.infra.kiwoom.client.KiwoomClient
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** 증권사. 이름은 token.api_name 컬럼에 저장되는 값과 같다. */
enum class Broker {
    KIS, KIWOOM;

    companion object {
        fun from(apiName: String?): Broker = entries.find { it.name == apiName }
            ?: throw BadRequestException("지원하지 않는 증권사입니다. KIS 또는 KIWOOM을 지정하세요.")
    }
}

data class AppKeys(val appKey: String, val secretKey: String) {
    override fun toString() = "AppKeys(****)"
}

@Service
class TokenService(
    private val tokenRepository: TokenRepository,
    private val sysConfigService: SysConfigService,
    private val memberAccountRepository: MemberAccountRepository,
    private val kiwoomClient: KiwoomClient,
    private val objectMapper: ObjectMapper,
    @Value("\${api.main-api.is-mock:false}") private val isMock: Boolean,
    private val kisClient: KisClient
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** 증권사와 회원이 모두 일치하는 유효한 토큰을 돌려준다. 만료가 1시간 안쪽이면 새로 발급한다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    fun getValidToken(req: TokenFindReq): TokenRes {
        // "string"은 Swagger 기본 입력값이다. 비어 있으면 시스템(수집용) 토큰으로 처리한다.
        val memberId = req.memberId?.takeUnless { it.isBlank() || it == "string" }
        val broker = Broker.from(req.apiName)

        val lastToken = if (memberId == null) {
            tokenRepository.findFirstByApiNameAndMemberIdIsNullOrderByCreatedAtDesc(broker.name)
        } else {
            tokenRepository.findFirstByApiNameAndMemberIdOrderByCreatedAtDesc(broker.name, memberId)
        }

        if (lastToken != null) {
            if (lastToken.expiredDt.isAfter(LocalDateTime.now().plusHours(1))) {
                return TokenRes.from(lastToken)
            }
            // 한투 토큰은 폐기 요청 없이 만료되게 둔다. 최대 1시간이면 끝나고,
            // 먼저 시작한 수집이 아직 그 토큰을 쓰고 있을 수 있기 때문이다.
            if (broker == Broker.KIWOOM) revokeToken(lastToken) else tokenRepository.delete(lastToken)
        }

        return issueNewToken(memberId, broker)
    }

    private fun issueNewToken(memberId: String?, broker: Broker): TokenRes {
        val keys = getAppKeys(memberId, broker)

        // 증권사마다 응답 필드 이름과 날짜 형식이 다르다.
        val token = when (broker) {
            Broker.KIWOOM -> {
                val node = objectMapper.readTree(kiwoomClient.issueToken(keys.appKey, keys.secretKey).body)
                Token(
                    token = node.path("token").asText(),
                    tokenType = "Bearer",
                    expiredDt = parseExpiry(node.path("expires_dt").asText(), KIWOOM_DATE, broker),
                    apiName = broker.name,
                    memberId = memberId
                )
            }
            Broker.KIS -> {
                val node = objectMapper.readTree(kisClient.issueToken(keys.appKey, keys.secretKey).body)
                Token(
                    token = node.path("access_token").asText(),
                    tokenType = node.path("token_type").asText("Bearer"),
                    expiredDt = parseExpiry(node.path("access_token_token_expired").asText(), KIS_DATE, broker),
                    apiName = broker.name,
                    memberId = memberId
                )
            }
        }
        check(token.token.isNotBlank()) { "${broker.name} 토큰 발급 응답에 토큰이 없습니다." }

        return TokenRes.from(tokenRepository.save(token))
    }

    private fun parseExpiry(value: String, format: DateTimeFormatter, broker: Broker): LocalDateTime {
        check(value.isNotBlank()) { "${broker.name} 토큰 발급에 실패했습니다. 등록된 앱 키를 확인하세요." }
        return LocalDateTime.parse(value, format)
    }

    /** 토큰을 발급한 증권사에 폐기를 요청하고 DB에서 지운다. */
    fun revokeToken(tokenEntity: Token) {
        try {
            val broker = Broker.from(tokenEntity.apiName)
            val keys = getAppKeys(tokenEntity.memberId, broker)
            when (broker) {
                Broker.KIWOOM -> kiwoomClient.revokeToken(keys.appKey, keys.secretKey, tokenEntity.token)
                Broker.KIS -> kisClient.revokeToken(keys.appKey, keys.secretKey, tokenEntity.token)
            }
        } catch (e: Exception) {
            // 이미 만료된 토큰이면 실패할 수 있다. DB에서는 그대로 지운다.
            log.info("토큰 폐기 API 호출 실패 (이미 만료되었을 수 있음): ${e.javaClass.simpleName}")
        }
        tokenRepository.delete(tokenEntity)
    }

    fun getAppKeys(memberId: String?, apiName: String?): AppKeys = getAppKeys(memberId, Broker.from(apiName))

    private fun getAppKeys(memberId: String?, broker: Broker): AppKeys =
        if (memberId == null) systemKeys(broker) else memberKeys(memberId, broker)

    private fun systemKeys(broker: Broker): AppKeys {
        val prefix = "${if (isMock) "MOCK" else "MAIN"}_${broker.name}"
        return AppKeys(
            appKey = sysConfigService.getRequiredValue("${prefix}_APP_KEY"),
            secretKey = sysConfigService.getRequiredValue("${prefix}_APP_SECRET")
        )
    }

    private fun memberKeys(memberId: String, broker: Broker): AppKeys {
        // 회원 계좌에는 키움 키만 등록한다. 시세용 한투 키는 시스템 설정에 있다.
        if (broker != Broker.KIWOOM) throw BadRequestException("회원 계좌 키는 키움만 지원합니다.")
        val id = memberId.toLongOrNull() ?: throw BadRequestException("회원 번호가 올바르지 않습니다.")
        val accounts = memberAccountRepository.findAllByMemberMemberId(id)
            .filter { it.isActive == "Y" && !it.apiKey.isNullOrBlank() && !it.secretKey.isNullOrBlank() }
        if (accounts.isEmpty()) throw BadRequestException("API 키가 등록된 활성 계좌가 없습니다.")
        if (accounts.size > 1) throw BadRequestException("API 키가 등록된 활성 계좌가 여러 개입니다. 하나만 활성으로 두세요.")
        return AppKeys(accounts.single().apiKey!!, accounts.single().secretKey!!)
    }

    companion object {
        private val KIWOOM_DATE = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
        private val KIS_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    }
}
