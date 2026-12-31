package com.ats.server.global.config

import com.ats.server.global.migration.SecretMigration
import org.springframework.boot.Banner
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder

/** 빈을 하나도 만들지 않는 빈 설정. DB와 외부에 연결하지 않고 StartupGuard의 설정 검사만 실행된다. */
private class EmptyConfig

/**
 * 배포 스크립트가 돌고 있는 서버를 교체하기 전에 새 이미지로 실행한다(deploy/app.sh).
 * 서버와 똑같은 .env와 application-prd.yml을 읽어 검사하고, 문제가 있으면 0이 아닌 값으로 끝난다.
 */
fun main(args: Array<String>) {
    SpringApplicationBuilder(EmptyConfig::class.java)
        .web(WebApplicationType.NONE)
        .bannerMode(Banner.Mode.OFF)
        .logStartupInfo(false)
        .run(*args)
        .use { context ->
            // 옮기기와 버전 교체가 겹치면 자동 복구된 이전 버전이 암호화된 키를 읽지 못할 수 있다.
            val mode = SecretMigration.Mode.parse(context.environment.getProperty("ats.data.migration").orEmpty())
            check(mode == SecretMigration.Mode.NONE) { "배포할 때는 .env의 ATS_DATA_MIGRATION이 none이어야 합니다." }
        }
    println("설정 검사 통과")
}
