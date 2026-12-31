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
        when (Mode.parse(mode)) {
            Mode.NONE -> return
            Mode.ENCRYPT -> transaction.executeWithoutResult {
                val passwords = hashPasswords()
                log.info("평문 정리 완료: 비밀번호 ${passwords}건, API 키 ${convertKeys(::encryptChecked)}건")
            }
            Mode.DECRYPT -> transaction.executeWithoutResult {
                log.warn("API 키 ${convertKeys(cipher::decrypt)}건을 평문으로 되돌렸습니다. (이전 버전 복구용)")
            }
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
                val after = convertAt("member_account $id 번 $column", before, convert)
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
            val after = convertAt("sys_config $code", before, convert)
            if (after != before) {
                jdbc.update("update sys_config set config_value = ? where config_code = ?", after, code)
                changed++
            }
        }
        return changed
    }

    /** 이미 암호화된 값은 그대로 두되, 풀 수 없는 값이면 나중에 decrypt가 막히므로 지금 알린다. */
    private fun encryptChecked(value: String): String {
        if (cipher.isEncrypted(value)) cipher.decrypt(value)
        return cipher.encrypt(value)
    }

    private fun convertAt(place: String, value: String, convert: (String) -> String): String =
        try {
            convert(value)
        } catch (e: IllegalStateException) {
            throw IllegalStateException("$place 값을 바꾸지 못해 아무것도 바꾸지 않았습니다. ${e.message}", e)
        }

    enum class Mode {
        NONE, ENCRYPT, DECRYPT;

        companion object {
            fun parse(value: String): Mode {
                val name = value.trim().ifEmpty { NONE.name }
                return entries.find { it.name.equals(name, ignoreCase = true) }
                    ?: error("ATS_DATA_MIGRATION 값은 none, encrypt, decrypt 중 하나여야 합니다.")
            }
        }
    }

    private fun requireFits(table: String, column: String, value: String) {
        val size = jdbc.query("select $column from $table where 1 = 0", ResultSetExtractor { rs -> rs.metaData.getPrecision(1) }) ?: 0
        check(size == 0 || value.length <= size) {
            "$table.$column 칸이 짧아 암호화한 값을 저장할 수 없습니다. db/001_widen_account_keys.sql 을 먼저 실행하세요."
        }
    }
}
