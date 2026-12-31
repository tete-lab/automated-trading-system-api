package com.ats.server.domain.token.entity

import com.ats.server.global.crypto.EncryptedStringConverter
import jakarta.persistence.*
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.UpdateTimestamp
import java.time.LocalDateTime

/**
 * 증권사 토큰. 항상 암호화해 저장한다.
 * 1단계 버전은 암호화된 토큰을 읽지 못하므로 1단계가 쓰는 token 테이블은 건드리지 않고 새 테이블에 저장한다.
 */
@Entity
@Table(name = "broker_token", indexes = [Index(name = "idx_broker_token_account", columnList = "account_id")])
class Token(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "broker_token_id")
    val id: Long? = null,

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
