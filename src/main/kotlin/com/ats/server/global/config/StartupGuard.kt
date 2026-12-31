package com.ats.server.global.config

import com.ats.server.global.crypto.SecretCipher
import com.ats.server.global.migration.SecretMigration
import com.ats.server.global.security.AdminBootstrap
import com.ats.server.global.security.JwtConfig
import org.apache.commons.logging.Log
import org.springframework.boot.SpringApplication
import org.springframework.boot.env.EnvironmentPostProcessor
import org.springframework.boot.logging.DeferredLogFactory
import org.springframework.core.Ordered
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

/**
 * 서버가 DB에 붙기 전에 설정을 검사한다.
 *
 * 1. 운영(prd)이 아니면 원격 DB에 연결하지 않는다.
 * 2. 원격 DB에서는 기동만으로 테이블 구조가 바뀌지 않도록 ddl-auto를 막는다.
 * 3. 꼭 필요한 비밀값이 없거나 형식이 틀리면 이유를 알려주고 멈춘다. (배포 전 검사 ConfigCheck도 이 검사를 쓴다)
 */
class StartupGuard(logFactory: DeferredLogFactory) : EnvironmentPostProcessor, Ordered {

    private val log: Log = logFactory.getLog(StartupGuard::class.java)

    // 설정 파일(application-*.yml)을 다 읽은 뒤에 실행한다.
    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        val production = PRODUCTION_PROFILE in environment.activeProfiles
        val dbUrl = environment.getProperty("spring.datasource.url").orEmpty()

        if (dbUrl.isNotBlank() && !isLocalDatabase(dbUrl)) {
            check(production) {
                "운영(prd) 프로필이 아닌데 DB 주소가 이 컴퓨터가 아닙니다. 원격 DB 보호를 위해 시작하지 않습니다. " +
                    "로컬에서는 SPRING_PROFILES_ACTIVE=local 로 실행하세요."
            }
            blockSchemaChanges(environment)
        }

        val missing = requiredSettings(production).filter { (property, _) ->
            environment.getProperty(property).isNullOrBlank()
        }
        check(missing.isEmpty()) {
            "필수 환경변수가 없습니다: ${missing.joinToString { it.second }}. .env.example 을 참고해 값을 넣어주세요."
        }
        requireValidFormats(environment)
    }

    // 형식이 틀리면 빈을 만들 때도 멈추지만, 여러 개가 틀렸을 때 한 번에 알려주려고 여기서 모아 검사한다.
    private fun requireValidFormats(environment: ConfigurableEnvironment) {
        fun value(property: String) = environment.getProperty(property).orEmpty()
        val problems = listOf<() -> Unit>(
            { JwtConfig.requireValidSecret(value("jwt.secret")) },
            { SecretCipher.decodeKey(value("ats.encryption.key")) },
            { AdminBootstrap.requireValid(value("ats.admin.email"), value("ats.admin.password")) },
            { SecretMigration.Mode.parse(value("ats.data.migration")) },
        ).mapNotNull { check -> runCatching(check).exceptionOrNull()?.message }
        check(problems.isEmpty()) { "환경변수 형식이 틀렸습니다. ${problems.joinToString(" ")}" }
    }

    private fun blockSchemaChanges(environment: ConfigurableEnvironment) {
        val configured = SCHEMA_PROPERTIES.mapNotNull { environment.getProperty(it) }
        if (configured.any { it.lowercase() !in SAFE_DDL_MODES }) {
            log.warn("원격 DB에서는 테이블 구조 자동 변경을 허용하지 않습니다. ddl-auto를 none으로 바꿔 시작합니다.")
        }
        environment.propertySources.addFirst(
            MapPropertySource("atsSchemaGuard", SCHEMA_PROPERTIES.associateWith { "none" } + ("spring.jpa.generate-ddl" to "false"))
        )
    }

    private fun requiredSettings(production: Boolean): List<Pair<String, String>> {
        val always = listOf(
            "jwt.secret" to "JWT_SECRET",
            "ats.encryption.key" to "ATS_ENCRYPTION_KEY",
        )
        val productionOnly = listOf(
            "mail.username" to "MAIL_USERNAME",
            "mail.password" to "MAIL_PASSWORD",
            "mail.recipients" to "MAIL_RECIPIENTS",
        )
        return if (production) always + productionOnly else always
    }

    companion object {
        const val PRODUCTION_PROFILE = "prd"
        private val SAFE_DDL_MODES = setOf("none", "validate")
        private val SCHEMA_PROPERTIES = listOf(
            "spring.jpa.hibernate.ddl-auto",
            "spring.jpa.properties.hibernate.hbm2ddl.auto",
            "spring.jpa.properties.jakarta.persistence.schema-generation.database.action",
        )
        private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "[::1]", "::1")

        fun isLocalDatabase(url: String): Boolean {
            val lower = url.lowercase()
            if (lower.startsWith("jdbc:h2:")) {
                return !lower.startsWith("jdbc:h2:tcp:") && !lower.startsWith("jdbc:h2:ssl:")
            }
            // jdbc:mysql://host1:3306,host2:3306/db?... 처럼 여러 개면 전부 로컬이어야 한다.
            val authority = lower.substringAfter("://", "").substringBefore("/").substringBefore("?")
            if (authority.isBlank()) return false
            return authority.split(",").all { host ->
                val name = host.substringAfterLast("@")
                val withoutPort = if (name.startsWith("[")) name.substringBefore("]") + "]" else name.substringBefore(":")
                withoutPort in LOCAL_HOSTS
            }
        }
    }
}
