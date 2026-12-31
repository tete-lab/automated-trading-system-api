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
import java.net.URI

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
        val dbUrl = read(environment, "spring.datasource.url")

        if (dbUrl.isNotBlank() && !isLocalDatabase(dbUrl)) {
            check(production) {
                "운영(prd) 프로필이 아닌데 DB 주소가 이 컴퓨터가 아닙니다. 원격 DB 보호를 위해 시작하지 않습니다. " +
                    "로컬에서는 SPRING_PROFILES_ACTIVE=local 로 실행하세요."
            }
            blockSchemaChanges(environment)
        }

        val missing = requiredSettings(production).filter { (property, _) ->
            read(environment, property).isBlank()
        }
        check(missing.isEmpty()) {
            "필수 환경변수가 없거나 읽을 수 없습니다: ${missing.joinToString { it.second }}. .env.example 을 참고해 값을 넣어주세요."
        }
        requireValidFormats(environment, production)
    }

    // 값 안의 ${이름}을 풀 수 없으면 Spring의 오류 문구에 값이 통째로 들어가므로, 없는 값으로 보고 이름만 알려준다.
    private fun read(environment: ConfigurableEnvironment, property: String): String =
        runCatching { environment.getProperty(property) }.getOrNull().orEmpty()

    // 형식이 틀리면 빈을 만들 때도 멈추지만, 여러 개가 틀렸을 때 한 번에 알려주려고 여기서 모아 검사한다.
    private fun requireValidFormats(environment: ConfigurableEnvironment, production: Boolean) {
        fun value(property: String) = read(environment, property)
        val checks = listOf<() -> Unit>(
            { JwtConfig.requireValidSecret(value("jwt.secret")) },
            { SecretCipher.decodeKey(value("ats.encryption.key")) },
            { AdminBootstrap.requireValid(value("ats.admin.email"), value("ats.admin.password")) },
            { SecretMigration.Mode.parse(value("ats.data.migration")) },
        ) + if (production) productionFormatChecks(::value) else emptyList()
        val problems = checks.mapNotNull { check -> runCatching(check).exceptionOrNull()?.message }
        check(problems.isEmpty()) { "설정이 틀렸습니다. ${problems.joinToString(" ")}" }
    }

    // 운영 설정 파일이 비었거나 메일 주소가 틀리면 교체한 뒤나 18시 메일 때에야 드러나므로 미리 막는다. 값은 알려주지 않는다.
    private fun productionFormatChecks(value: (String) -> String) = listOf<() -> Unit>(
        {
            require(value("spring.datasource.url").startsWith("jdbc:")) {
                "application-prd.yml의 spring.datasource.url에 jdbc:로 시작하는 DB 주소가 필요합니다."
            }
        },
        {
            val wrong = API_URLS.filterNot { isHttpUrl(value(it)) }
            require(wrong.isEmpty()) { "application-prd.yml에 http(s) 주소가 필요합니다: ${wrong.joinToString()}." }
        },
        { require(isEmail(value("mail.username"))) { "MAIL_USERNAME은 이메일 주소여야 합니다." } },
        {
            require(value("mail.recipients").split(",").all { isEmail(it.trim()) }) {
                "MAIL_RECIPIENTS는 이메일 주소를 쉼표로 구분해 적어야 합니다."
            }
        },
    )

    private fun isHttpUrl(value: String): Boolean =
        runCatching { URI(value) }.getOrNull()?.let { it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() } ?: false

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
        // 기본값이 없어 하나라도 빠지면 서버가 뜨지 않는 주소
        private val API_URLS = listOf(
            "api.kis.base-url",
            "api.kis.mock-base-url",
            "api.kiwoom.base-url",
            "api.kiwoom.mock-base-url",
            "api.krx.base-url",
            "api.public-data.base-url",
        )
        private val EMAIL = Regex("""[^\s@,;<>]+@[^\s@,;<>]+\.[^\s@,;<>]+""")

        fun isEmail(value: String): Boolean = EMAIL.matches(value)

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
