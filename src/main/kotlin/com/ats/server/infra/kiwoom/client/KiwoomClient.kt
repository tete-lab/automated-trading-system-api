package com.ats.server.infra.kiwoom.client

import org.springframework.beans.factory.annotation.Qualifier
import com.ats.server.domain.apilog.entity.ApiLog
import com.ats.server.domain.apilog.repository.ApiLogRepository
import com.ats.server.infra.kiwoom.dto.KiwoomApiResult
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.RestTemplate
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Async
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.annotation.Propagation
@Component
class KiwoomClient(
    private val apiLogRepository: ApiLogRepository,
    @Value("\${api.kiwoom.base-url}") private val baseUrl: String,
    @Value("\${api.kiwoom.mock-base-url}") private val mockUrl: String,
    @Value("\${api.main-api.is-mock:false}") private val isMock: Boolean,
    @Qualifier("brokerRestTemplate") private val restTemplate: RestTemplate
) {

    // 로거 설정
    private val log = LoggerFactory.getLogger(javaClass)

    // isMock에 따라 URL 분기 처리
    private val targetUrl = if (isMock) mockUrl else baseUrl

    /** virtual: 회원 계좌의 모의투자 여부. 시스템 키는 null로 두면 서버 설정(is-mock)을 따른다. */
    fun issueToken(appKey: String, secretKey: String, virtual: Boolean? = null): KiwoomApiResult {
        val url = "${urlFor(virtual)}/oauth2/token"
        val body = mapOf(
            "grant_type" to "client_credentials",
            "appkey" to appKey,
            "secretkey" to secretKey
        )
        val headers = HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON }

        return callKiwoomApi(url, HttpMethod.POST, HttpEntity(body, headers), "접근토큰발급")
    }

    fun revokeToken(appKey: String, secretKey: String, token: String, virtual: Boolean? = null) {
        val url = "${urlFor(virtual)}/oauth2/revoke"
        val body = mapOf(
            "appkey" to appKey,
            "secretkey" to secretKey,
            "token" to token
        )
        val headers = HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            setBearerAuth(token)
        }

        callKiwoomApi(url, HttpMethod.POST, HttpEntity(body, headers), "접근토큰폐기")
    }

    private fun urlFor(virtual: Boolean?) = when (virtual) {
        null -> targetUrl
        true -> mockUrl
        false -> baseUrl
    }

    private fun callKiwoomApi(
        url: String,
        method: HttpMethod,
        entity: HttpEntity<Map<String, String>>,
        apiName: String
    ): KiwoomApiResult {
        val reqParamsString = entity.body.toString()
        val maskedReqParams = maskSensitiveData(reqParamsString)

        var statusCode = 0
        var responseBody: String? = null
        var errorMsg: String? = null

        val maxRetry = 3
        var retryCount = 0

        try {
            // [중요] getBody()만 하는 게 아니라 ResponseEntity 전체를 받음
            val responseEntity = restTemplate.exchange(url, method, entity, String::class.java)

            val body = responseEntity.body ?: ""
            val headers = responseEntity.headers

            // [헤더 파싱] cont-yn과 next-key 추출
            val contYn = headers.getFirst("cont-yn")
            val nextKey = headers.getFirst("next-key")

            val hasNext = "Y".equals(contYn, ignoreCase = true)

            return KiwoomApiResult(body, hasNext, nextKey)

        } catch (e: RestClientResponseException) {
            // 수정 포인트 2: 4xx, 5xx 에러 발생 시 응답 본문(에러 메시지) 가져오기
            statusCode = e.statusCode.value()
            responseBody = e.responseBodyAsString
            errorMsg = "HTTP ERROR: ${e.statusCode} - ${e.responseBodyAsString}"
            throw e
        } catch (e: Exception) {
            statusCode = 500
            errorMsg = "SYSTEM ERROR: ${e.message}"

            retryCount++
            if (retryCount >= maxRetry) {
                log.error(">>> [API FAIL] $apiName 3회 재시도 실패: ${e.message}")
                throw e
            }
            log.warn(">>> [API RETRY] $apiName ($retryCount/$maxRetry) - ${e.message}")
            Thread.sleep(500) // 0.5초 대기 후 재시도

            throw e
        } finally {
            // 성공이든 실패(예외)든 로그 저장
            // 속도 개선을 위해 일단 주석처리
            /*saveApiLog(
                apiName = apiName,
                url = url,
                method = method.name(),
                reqParams = maskedReqParams,
                // 토큰 발급일 땐 응답도 마스킹, 그 외엔 에러메시지 혹은 정상응답 저장
                resBody = if (apiName == "접근토큰발급" && errorMsg == null) "TOKEN_MASKED" else (errorMsg ?: responseBody),
                statusCode = statusCode
            )*/
        }
    }
    // [수정] REQUIRES_NEW를 사용하여 호출한 곳의 트랜잭션과 상관없이 별도의 쓰기 트랜잭션을 실행합니다.
    @Async // 비동기로 실행하여 메인 로직의 대기를 없앰
    @Transactional(propagation = Propagation.REQUIRES_NEW)
     fun saveApiLog(apiName: String, url: String, method: String, reqParams: String?, resBody: String?, statusCode: Int) {
        try {
            val safeResBody = if ((resBody?.length ?: 0) > 60000) {
                resBody?.substring(0, 60000) + "...(truncated)"
            } else {
                resBody
            }

            apiLogRepository.save(
                ApiLog(
                    apiName = apiName,
                    url = url,
                    method = method,
                    reqParams = reqParams,
                    resBody = safeResBody,
                    statusCode = statusCode
                )
            )
        } catch (e: Exception) {
            log.info("WARN: API 로그 저장 실패 - ${e.message}")
        }
    }

    private fun maskSensitiveData(input: String): String {
        return input.replace(Regex("(appkey|appsecret|secretkey|token)=[^,)]+"), "$1=****")
    }



    /**
     * ka10005: 주식일주월시분요청 (POST 방식)
     * 문서 27p 기준: /api/dostk/mrkcond
     */
    fun fetchDailyPrice(token: String, stockCode: String, strTarget: String, nextKey: String? = null): KiwoomApiResult {
        val path = "/api/dostk/mrkcond"
        val url = "$targetUrl$path"

        // [수정] POST 방식이므로 Body에 파라미터를 담습니다.
        val body = mapOf(
            "stk_cd" to stockCode,
            "qry_dt" to strTarget,
            "indc_tp" to "0" //0:수량, 1:금액(백만원) 문서엔 이렇게 써있는데 상관없는듯;
        )

        val headers = HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            setBearerAuth(token)
            // set("authorization","Bearer" + token)
            set("api-id", "ka10086") // [중요] tr명
            // [연속 조회 설정]
            if (nextKey.isNullOrBlank()) {
                set("cont-yn", "N")
                set("next-key", "")
            } else {
                set("cont-yn", "Y")      // 연속 조회 하겠다
                set("next-key", nextKey) // 이전 응답에서 받은 키
            }

        }

        // 기존에 만드신 callKiwoomApi(url, HttpMethod.POST, ...)를 그대로 활용
        return callKiwoomApi(url, HttpMethod.POST, HttpEntity(body, headers), "일별주가요청")
    }

    /**
     * ka10001: 주식기본정보요청
     * URL: /api/dostk/stkinfo
     */
    fun fetchStockFundamental(token: String, stockCode: String, nextKey: String? = null): KiwoomApiResult {
        val path = "/api/dostk/stkinfo"
        val url = "$targetUrl$path"

        val body = mapOf(
            "stk_cd" to stockCode
        )

        val headers = HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            setBearerAuth(token)
            set("api-id", "ka10001") // TR명
            // [연속 조회 설정]
            if (nextKey.isNullOrBlank()) {
                set("cont-yn", "N")
                set("next-key", "")
            } else {
                set("cont-yn", "Y")      // 연속 조회 하겠다
                set("next-key", nextKey) // 이전 응답에서 받은 키
            }
        }

        return callKiwoomApi(url, HttpMethod.POST, HttpEntity(body, headers), "주식기본정보요청")
    }
}