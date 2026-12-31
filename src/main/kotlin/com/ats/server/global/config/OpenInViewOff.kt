package com.ats.server.global.config

import org.springframework.boot.SpringApplication
import org.springframework.boot.env.EnvironmentPostProcessor
import org.springframework.core.Ordered
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

/**
 * spring.jpa.open-in-view를 항상 끈다. 켜져 있으면(Spring 기본값) 요청 하나가 처음 읽은 값을 계속 돌려써서,
 * 겹친 요청이 방금 저장한 값(즉시 정지 등)을 옛 값으로 덮어쓴다.
 * 운영 설정 파일은 저장소 밖에 있으므로 거기에 다른 값이 있어도 여기서 정한 값이 이긴다.
 */
class OpenInViewOff : EnvironmentPostProcessor, Ordered {
    // 설정 파일을 다 읽은 뒤에 실행한다.
    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) =
        environment.propertySources.addFirst(MapPropertySource("atsOpenInViewOff", mapOf("spring.jpa.open-in-view" to "false")))
}
