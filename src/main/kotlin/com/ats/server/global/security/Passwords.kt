package com.ats.server.global.security

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import java.security.MessageDigest
import java.util.Base64

private val BCRYPT_HASH = Regex("^\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}$")

/** 저장된 값이 해시인지, 예전 평문인지 구분한다. */
fun isPasswordHash(stored: String): Boolean = BCRYPT_HASH.matches(stored)

@Configuration
class PasswordConfig {
    @Bean
    fun passwordEncoder(): PasswordEncoder = LongPasswordEncoder(BCryptPasswordEncoder())
}

/**
 * BCrypt는 72바이트(한글 24자)까지만 받는다. 더 긴 비밀번호는 SHA-256으로 줄인 뒤 BCrypt에 넣는다.
 * 72바이트 이하는 BCrypt를 그대로 쓰므로 이미 저장된 해시와 호환된다.
 */
internal class LongPasswordEncoder(private val bcrypt: PasswordEncoder) : PasswordEncoder {
    override fun encode(raw: CharSequence): String = bcrypt.encode(shorten(raw))
    override fun matches(raw: CharSequence, encoded: String?): Boolean = bcrypt.matches(shorten(raw), encoded)

    private fun shorten(raw: CharSequence): CharSequence {
        val bytes = raw.toString().toByteArray()
        if (bytes.size <= BCRYPT_MAX_BYTES) return raw
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    private companion object {
        const val BCRYPT_MAX_BYTES = 72
    }
}
