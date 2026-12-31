package com.ats.server.domain.member.entity

import com.ats.server.global.entity.BaseEntity
import jakarta.persistence.*
import java.time.LocalDateTime

@Entity
@Table(name = "member")
class Member(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "member_id")
    val memberId: Long? = null,

    @Column(nullable = false, unique = true, length = 100)
    var email: String,

    @Column(nullable = false, length = 200)
    var password: String, // BCrypt 해시. 예전 평문은 로그인하거나 SecretMigration을 돌리면 해시로 바뀐다.

    @Column(nullable = false, length = 50)
    var name: String,

    @Column(length = 20)
    var role: String = "USER",

    @Column(name = "login_fail_count")
    var loginFailCount: Int = 0,

    @Column(name = "last_login_at")
    var lastLoginAt: LocalDateTime? = null

) : BaseEntity()