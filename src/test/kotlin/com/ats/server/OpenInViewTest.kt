package com.ats.server

import com.ats.server.global.config.OpenInViewOff
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.boot.env.EnvironmentPostProcessor
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.support.SpringFactoriesLoader
import kotlin.test.assertContains
import kotlin.test.assertEquals

class OpenInViewTest {
    @Test
    fun `운영 설정 파일이 켜 두어도 open-in-view는 꺼진다`() {
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(MapPropertySource("application-prd.yml", mapOf("spring.jpa.open-in-view" to "true")))
        OpenInViewOff().postProcessEnvironment(environment, SpringApplication())
        assertEquals("false", environment.getProperty("spring.jpa.open-in-view"))
        assertContains(SpringFactoriesLoader.loadFactoryNames(EnvironmentPostProcessor::class.java, null), OpenInViewOff::class.java.name)
    }
}
