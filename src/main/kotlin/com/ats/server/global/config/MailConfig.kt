package com.ats.server.global.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.JavaMailSenderImpl
import java.util.Properties

/** 메일 계정은 환경변수 MAIL_USERNAME, MAIL_PASSWORD로 받는다. 운영에서 비어 있으면 StartupGuard가 시작을 막는다. */
@Configuration
class MailConfig(
    @Value("\${mail.username:}") private val username: String,
    @Value("\${mail.password:}") private val password: String,
) {
    @Bean
    fun javaMailService(): JavaMailSender = JavaMailSenderImpl().apply {
        host = "smtp.gmail.com"
        port = 465
        username = this@MailConfig.username
        password = this@MailConfig.password
        javaMailProperties = Properties().apply {
            setProperty("mail.transport.protocol", "smtp")
            setProperty("mail.smtp.auth", "true")
            setProperty("mail.smtp.ssl.enable", "true")
            setProperty("mail.smtp.ssl.checkserveridentity", "true")
        }
    }
}
