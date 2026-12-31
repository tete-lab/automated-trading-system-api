package com.ats.server.migration

import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.sysconfig.service.SysConfigService
import com.ats.server.global.crypto.SecretCipher
import com.ats.server.global.migration.SecretMigration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@SpringBootTest
class SecretMigrationTest @Autowired constructor(
    private val migration: SecretMigration,
    private val jdbc: JdbcTemplate,
    private val encoder: PasswordEncoder,
    private val accounts: MemberAccountRepository,
    private val configs: SysConfigService,
) {
    private val longSecret = "s".repeat(180) // 한투 시크릿 길이

    @BeforeEach
    fun insertLegacyRows() {
        jdbc.update("insert into member(member_id, email, password, name, role, login_fail_count) values (900, 'old@test.dev', 'plain-pw', 'old', 'USER', 0)")
        jdbc.update(
            "insert into member_account(member_account_id, member_id, account_num, api_key, secret_key, buy_rsi, sell_rsi, is_virtual, is_active) values (900, 900, '1', 'plain-key', ?, 30, 70, 'N', 'Y')",
            longSecret
        )
        jdbc.update("insert into sys_config(config_code, config_value) values ('MAIN_KIS_APP_KEY', 'plain-kis'), ('MAX_BUY_LIMIT', '1000')")
    }

    @AfterEach
    fun cleanUp() {
        jdbc.execute("alter table member_account alter column secret_key varchar(512)")
        listOf("member_account", "member", "sys_config").forEach { jdbc.update("delete from $it") }
    }

    private fun column(sql: String) = jdbc.queryForObject(sql, String::class.java)!!
    private fun apiKey() = column("select api_key from member_account where member_account_id = 900")
    private fun secretKey() = column("select secret_key from member_account where member_account_id = 900")
    private fun kisKey() = column("select config_value from sys_config where config_code = 'MAIN_KIS_APP_KEY'")
    private fun password() = column("select password from member where member_id = 900")

    @Test
    fun `옮기기 전 평문 데이터도 그대로 읽힌다`() {
        assertEquals("plain-key", accounts.findById(900).get().apiKey)
        assertEquals("plain-kis", configs.getRequiredValue("MAIN_KIS_APP_KEY"))
    }

    @Test
    fun `평문을 암호화해도 서버는 같은 값을 읽고, 두 번 실행해도 결과가 같다`() {
        migration.migrate("encrypt")

        listOf(apiKey(), secretKey(), kisKey()).forEach { assertTrue(it.startsWith("enc:v1:")) }
        assertTrue(encoder.matches("plain-pw", password()))
        assertEquals("plain-key", accounts.findById(900).get().apiKey)
        assertEquals(longSecret, accounts.findById(900).get().secretKey)
        assertEquals("plain-kis", configs.getRequiredValue("MAIN_KIS_APP_KEY"))
        assertEquals("1000", column("select config_value from sys_config where config_code = 'MAX_BUY_LIMIT'"))

        val before = listOf(apiKey(), secretKey(), kisKey(), password())
        migration.migrate("encrypt")
        assertEquals(before, listOf(apiKey(), secretKey(), kisKey(), password()))
    }

    @Test
    fun `이전 버전으로 되돌릴 때 키를 평문으로 복구한다`() {
        migration.migrate("encrypt")
        migration.migrate("decrypt")

        assertEquals("plain-key", apiKey())
        assertEquals(longSecret, secretKey())
        assertEquals("plain-kis", kisKey())
    }

    @Test
    fun `칸이 짧으면 안내하고 아무것도 바꾸지 않는다`() {
        jdbc.execute("alter table member_account alter column secret_key varchar(200)")

        val error = assertThrows<IllegalStateException> { migration.migrate("encrypt") }

        assertTrue(error.message!!.contains("001_widen_account_keys.sql"))
        assertEquals("plain-key", apiKey())
        assertEquals("plain-pw", password())
    }

    @Test
    fun `72바이트가 넘는 평문 비밀번호도 해시로 바꾸고 그대로 로그인된다`() {
        val long = "가나다라마바사아자차카타파하".repeat(3) // 126바이트
        jdbc.update("update member set password = ? where member_id = 900", long)

        migration.migrate("encrypt")

        assertTrue(password().startsWith("$2"))
        assertTrue(encoder.matches(long, password()))
        assertFalse(encoder.matches(long.dropLast(1), password())) // 72바이트에서 잘라 비교하지 않는다
    }

    @Test
    fun `풀 수 없는 암호문이 있으면 어느 줄인지 알려주고 아무것도 바꾸지 않는다`() {
        for (broken in listOf("enc:v1:not base64!", "enc:v1:", "enc:v1:QUJD")) {
            jdbc.update("update member_account set secret_key = ? where member_account_id = 900", broken)
            for (mode in listOf("encrypt", "decrypt")) {
                val error = assertThrows<IllegalStateException> { migration.migrate(mode) }
                assertTrue(error.message!!.contains("member_account 900 번 secret_key"), error.message)
                assertEquals("plain-key", apiKey())
                assertEquals("plain-pw", password())
            }
        }
    }

    @Test
    fun `none이면 아무것도 하지 않고, 모르는 값이면 멈춘다`() {
        migration.migrate("none")
        assertEquals("plain-key", apiKey())
        assertThrows<IllegalStateException> { migration.migrate("typo") }
    }

    @Test
    fun `암호화 키가 다르면 읽지 못하고 이유를 알려준다`() {
        val one = SecretCipher(Base64.getEncoder().encodeToString(ByteArray(32) { 1 }))
        val two = SecretCipher(Base64.getEncoder().encodeToString(ByteArray(32) { 2 }))
        val encrypted = one.encrypt("value")

        assertNotEquals(encrypted, one.encrypt("value"))
        assertEquals("value", one.decrypt(encrypted))
        assertTrue(assertThrows<IllegalStateException> { two.decrypt(encrypted) }.message!!.contains("ATS_ENCRYPTION_KEY"))
        assertThrows<IllegalArgumentException> { SecretCipher("short") }
    }
}
