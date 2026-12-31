package com.ats.server.global.crypto

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * DB에 저장하는 API 키를 AES-256-GCM으로 암호화한다.
 * 암호화된 값은 "enc:v1:"로 시작한다. 이 표시가 없는 값은 예전 평문이므로 그대로 읽는다.
 */
@Component
class SecretCipher(@Value("\${ats.encryption.key:}") encodedKey: String) {

    private val key = SecretKeySpec(decodeKey(encodedKey), "AES")
    private val random = SecureRandom()

    fun encrypt(plain: String): String {
        if (isEncrypted(plain)) return plain
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return PREFIX + Base64.getEncoder().encodeToString(iv + cipher.doFinal(plain.toByteArray()))
    }

    fun decrypt(stored: String): String {
        if (!isEncrypted(stored)) return stored
        try {
            val bytes = Base64.getDecoder().decode(stored.removePrefix(PREFIX))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            return String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("저장된 키를 풀 수 없습니다. ATS_ENCRYPTION_KEY가 저장할 때와 같은 값인지 확인하세요.", e)
        }
    }

    fun isEncrypted(value: String) = value.startsWith(PREFIX)

    companion object {
        private const val PREFIX = "enc:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        private fun decodeKey(encoded: String): ByteArray {
            val bytes = runCatching { Base64.getDecoder().decode(encoded.trim()) }.getOrNull()
            require(bytes != null && bytes.size == 32) {
                "ATS_ENCRYPTION_KEY는 32바이트를 base64로 적은 값이어야 합니다. (만드는 방법: openssl rand -base64 32)"
            }
            return bytes
        }
    }
}
