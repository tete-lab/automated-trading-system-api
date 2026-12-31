package com.ats.server.global.security

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder

private val BCRYPT_HASH = Regex("^\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}$")

/** 저장된 값이 해시인지, 예전 평문인지 구분한다. */
fun isPasswordHash(stored: String): Boolean = BCRYPT_HASH.matches(stored)

@Configuration
class PasswordConfig {
    @Bean
    fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()
}
