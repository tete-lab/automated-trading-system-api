package com.ats.server.global.migration

import com.ats.server.global.crypto.SecretCipher
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.annotation.Order
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * 증권사 토큰을 SecretMigration과 같은 스위치(ATS_DATA_MIGRATION)로 옮긴다.
 * decrypt는 이전 버전으로 되돌리기 전에 쓴다. 이전 버전은 계좌를 구분하지 못하므로 계좌 토큰은 지운다. (다시 발급받으면 된다)
 */
@Component
@Order(1)
class TokenMigration(
    private val jdbc: JdbcTemplate,
    private val transaction: TransactionTemplate,
    private val cipher: SecretCipher,
    @Value("\${ats.data.migration:none}") private val mode: String,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) = migrate(mode)

    fun migrate(mode: String) {
        when (mode.trim().lowercase()) {
            "encrypt" -> transaction.executeWithoutResult { log.info("증권사 토큰 ${convert(cipher::encrypt)}건을 암호화했습니다.") }
            "decrypt" -> transaction.executeWithoutResult {
                val deleted = jdbc.update("delete from token where account_id is not null")
                log.warn("계좌 토큰 ${deleted}건을 지우고 시스템 토큰 ${convert(cipher::decrypt)}건을 평문으로 되돌렸습니다. (이전 버전 복구용)")
            }
        }
    }

    private fun convert(change: (String) -> String): Int =
        jdbc.query("select token_id, token from token") { rs, _ -> rs.getLong(1) to rs.getString(2) }.count { (id, before) ->
            val after = change(before)
            if (after != before) jdbc.update("update token set token = ? where token_id = ?", after, id)
            after != before
        }
}
