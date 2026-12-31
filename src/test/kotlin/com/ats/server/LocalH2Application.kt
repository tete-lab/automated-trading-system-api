package com.ats.server

import org.springframework.boot.fromApplication

/** 메모리 DB로 서버를 띄운다: ./gradlew bootTestRun (외부 API, 메일, 예약 작업은 모두 꺼져 있다) */
fun main(args: Array<String>) {
    fromApplication<AutomatedTradingSystemApiApplication>()
        .run("--spring.config.location=classpath:/ats-test.yml", *args)
}
