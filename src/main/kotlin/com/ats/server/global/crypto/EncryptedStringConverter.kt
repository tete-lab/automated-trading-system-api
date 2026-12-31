package com.ats.server.global.crypto

import jakarta.persistence.AttributeConverter
import jakarta.persistence.Converter
import org.springframework.stereotype.Component

/** 엔티티의 비밀값 컬럼을 저장할 때 암호화하고 읽을 때 푼다. */
@Component
@Converter
class EncryptedStringConverter(private val cipher: SecretCipher) : AttributeConverter<String, String> {
    override fun convertToDatabaseColumn(attribute: String?): String? = attribute?.let(cipher::encrypt)
    override fun convertToEntityAttribute(dbData: String?): String? = dbData?.let(cipher::decrypt)
}
