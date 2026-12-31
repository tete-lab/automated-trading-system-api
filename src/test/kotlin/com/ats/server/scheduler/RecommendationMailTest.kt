package com.ats.server.scheduler

import com.ats.server.domain.stock.service.StockEmailService
import com.ats.server.global.scheduler.StockDataScheduler
import org.junit.jupiter.api.Test
import org.mockito.Mockito.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.JavaMailSenderImpl
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.time.LocalDate
import kotlin.test.assertEquals

@SpringBootTest
class RecommendationMailTest @Autowired constructor(
    private val scheduler: StockDataScheduler,
    private val sender: JavaMailSender,
) {
    @MockitoBean lateinit var mail: StockEmailService

    @Test
    fun `환경변수로 받은 주소로 추천 메일을 보낸다`() {
        scheduler.sendDailyRecommendationEmail()
        verify(mail).sendDailyRecommendationEmail(LocalDate.now(), listOf("one@test.invalid", "two@test.invalid"))
    }

    @Test
    fun `메일 계정은 설정에서 읽고 기존과 같은 서버를 쓴다`() {
        val impl = sender as JavaMailSenderImpl
        assertEquals("sender@test.invalid", impl.username)
        assertEquals("smtp.gmail.com" to 465, impl.host to impl.port)
    }
}
