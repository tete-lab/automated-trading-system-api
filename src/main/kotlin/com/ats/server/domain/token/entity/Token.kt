package com.ats.server.domain.token.entity

import com.ats.server.global.crypto.EncryptedStringConverter
import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.UpdateTimestamp
import java.time.LocalDateTime

@Entity
@Table(name = "token")
class Token(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "token_id")
    val id: Long? = null,

    // DB에는 암호화해 저장한다. 예전 평문도 그대로 읽힌다.
    @Convert(converter = EncryptedStringConverter::class)
    @Column(name = "token", length = 2000, nullable = false)
    var token: String,

    @Column(name = "token_type", length = 200, nullable = false)
    var tokenType: String,

    @Column(name = "expired_dt")
    var expiredDt: LocalDateTime,

    @Column(name = "api_name", length = 50)
    val apiName: String? = null,

    @Column(name = "member_id", length = 50)
    val memberId: String? = null, // null이면 시스템(배치용) 토큰

    /** 회원 토큰은 계좌마다 따로 둔다. 시스템 토큰이면 null. */
    @Column(name = "account_id")
    val accountId: Long? = null
) {
    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    var createdAt: LocalDateTime? = null

    @UpdateTimestamp
    @Column(name = "updated_at")
    var updatedAt: LocalDateTime? = null
}
