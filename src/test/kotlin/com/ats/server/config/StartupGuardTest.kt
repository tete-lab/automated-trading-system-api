package com.ats.server.config

import com.ats.server.global.config.StartupGuard
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.SpringApplication
import org.springframework.boot.logging.DeferredLogFactory
import org.springframework.mock.env.MockEnvironment
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupGuardTest {
    private val remote = "jdbc:mysql://db.example.com:3306/ats"
    private val secrets = mapOf("jwt.secret" to "x", "ats.encryption.key" to "x")
    private val mail = mapOf("mail.username" to "x", "mail.password" to "x", "mail.recipients" to "x")

    private fun start(profile: String?, values: Map<String, String>): MockEnvironment {
        val env = MockEnvironment()
        profile?.let { env.setActiveProfiles(it) }
        values.forEach(env::setProperty)
        StartupGuard(DeferredLogFactory { it.get() }).postProcessEnvironment(env, SpringApplication())
        return env
    }

    @Test
    fun `운영이 아니면 원격 DB로 시작하지 않는다`() {
        for (profile in listOf(null, "local", "dev")) {
            val error = assertThrows<IllegalStateException> { start(profile, secrets + ("spring.datasource.url" to remote)) }
            assertTrue(error.message!!.contains("원격 DB"))
            assertFalse(error.message!!.contains("example.com"))
        }
        assertDoesNotThrow { start("local", secrets + ("spring.datasource.url" to "jdbc:mysql://localhost:3306/ats")) }
    }

    @Test
    fun `운영에서는 설정 파일에 update가 있어도 테이블 구조를 바꾸지 않는다`() {
        val env = start(
            "prd",
            secrets + mail + mapOf(
                "spring.datasource.url" to remote,
                "spring.jpa.hibernate.ddl-auto" to "update",
                "spring.jpa.properties.hibernate.hbm2ddl.auto" to "create",
                "spring.jpa.generate-ddl" to "true",
            )
        )
        assertEquals("none", env.getProperty("spring.jpa.hibernate.ddl-auto"))
        assertEquals("none", env.getProperty("spring.jpa.properties.hibernate.hbm2ddl.auto"))
        assertEquals("false", env.getProperty("spring.jpa.generate-ddl"))
    }

    @Test
    fun `없는 환경변수 이름을 모두 알려준다`() {
        val error = assertThrows<IllegalStateException> { start("prd", mapOf("spring.datasource.url" to remote)) }
        listOf("JWT_SECRET", "ATS_ENCRYPTION_KEY", "MAIL_USERNAME", "MAIL_PASSWORD", "MAIL_RECIPIENTS")
            .forEach { assertTrue(error.message!!.contains(it), it) }
    }

    @Test
    fun `로컬 DB 주소를 구분한다`() {
        listOf("jdbc:mysql://localhost/a", "jdbc:mysql://127.0.0.1:3306/a", "jdbc:mysql://[::1]:3306/a", "jdbc:h2:mem:a", "jdbc:mariadb://localhost:1,127.0.0.1:2/a")
            .forEach { assertTrue(StartupGuard.isLocalDatabase(it), it) }
        listOf(remote, "jdbc:mysql://localhost,db.example.com/a", "jdbc:mysql://localhost.example.com/a", "jdbc:mysql://u:p@db/a", "jdbc:h2:tcp://db/a", "jdbc:mysql:replication://db/a")
            .forEach { assertFalse(StartupGuard.isLocalDatabase(it), it) }
    }
}
