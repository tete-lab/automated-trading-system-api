package com.ats.server.global.migration

import com.ats.server.domain.sysconfig.service.SysConfigService
import com.ats.server.global.crypto.SecretCipher
import com.ats.server.global.security.isPasswordHash
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.annotation.Order
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.ResultSetExtractor
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * 예전에 평문으로 저장된 값을 한 번에 옮긴다. ATS_DATA_MIGRATION 을 넣었을 때만 실행된다.
 * - encrypt: 회원 비밀번호는 해시, API 키는 암호화. 이미 바뀐 값은 건너뛰므로 여러 번 실행해도 된다.
 * - decrypt: 이전 버전으로 되돌리기 전에 API 키를 평문으로 돌린다. 비밀번호 해시는 되돌릴 수 없고, 이전 버전은 쓰지 않는다.
 * 전체가 한 트랜잭션이라 중간에 실패하면 아무것도 바뀌지 않는다.
 */
@Component
@Order(1)
class SecretMigration(
    private val jdbc: JdbcTemplate,
    private val transaction: TransactionTemplate,
    private val cipher: SecretCipher,
    private val passwordEncoder: PasswordEncoder,
    @Value("\${ats.data.migration:none}") private val mode: String,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) = migrate(mode)

    fun migrate(mode: String) {
        when (mode.trim().lowercase()) {
            "", "none" -> return
            "encrypt" -> transaction.executeWithoutResult {
                val passwords = hashPasswords()
                log.info("평문 정리 완료: 비밀번호 ${passwords}건, API 키 ${convertKeys(cipher::encrypt)}건")
            }
            "decrypt" -> transaction.executeWithoutResult {
                log.warn("API 키 ${convertKeys(cipher::decrypt)}건을 평문으로 되돌렸습니다. (이전 버전 복구용)")
            }
            else -> error("ATS_DATA_MIGRATION 값은 none, encrypt, decrypt 중 하나여야 합니다.")
        }
    }

    private fun hashPasswords(): Int {
        val rows = jdbc.query("select member_id, password from member") { rs, _ -> rs.getLong(1) to rs.getString(2) }
            .filterNot { (_, password) -> isPasswordHash(password) }
        rows.forEach { (id, password) ->
            jdbc.update("update member set password = ? where member_id = ?", passwordEncoder.encode(password), id)
        }
        return rows.size
    }

    private fun convertKeys(convert: (String) -> String): Int {
        var changed = 0
        for (column in listOf("api_key", "secret_key")) {
            jdbc.query("select member_account_id, $column from member_account where $column is not null") { rs, _ ->
                rs.getLong(1) to rs.getString(2)
            }.forEach { (id, before) ->
                val after = convert(before)
                if (after != before) {
                    requireFits("member_account", column, after)
                    jdbc.update("update member_account set $column = ? where member_account_id = ?", after, id)
                    changed++
                }
            }
        }
        jdbc.query("select config_code, config_value from sys_config where config_value is not null") { rs, _ ->
            rs.getString(1) to rs.getString(2)
        }.filter { (code, value) -> SysConfigService.isSecret(code) && value.isNotBlank() }.forEach { (code, before) ->
            val after = convert(before)
            if (after != before) {
                jdbc.update("update sys_config set config_value = ? where config_code = ?", after, code)
                changed++
            }
        }
        return changed
    }

    private fun requireFits(table: String, column: String, value: String) {
        val size = jdbc.query("select $column from $table where 1 = 0", ResultSetExtractor { rs -> rs.metaData.getPrecision(1) }) ?: 0
        check(size == 0 || value.length <= size) {
            "$table.$column 칸이 짧아 암호화한 값을 저장할 수 없습니다. db/001_widen_account_keys.sql 을 먼저 실행하세요."
        }
    }
}
