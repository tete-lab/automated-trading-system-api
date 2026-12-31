package com.ats.server.global.security

import com.ats.server.domain.member.entity.Member
import com.ats.server.domain.member.repository.MemberRepository
import com.ats.server.global.config.StartupGuard
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.annotation.Order
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * 첫 관리자를 만든다. ATS_ADMIN_EMAIL 과 ATS_ADMIN_PASSWORD 가 둘 다 있을 때만 실행된다.
 * 이미 관리자인 회원은 건드리지 않으므로, 한 번 만든 뒤에는 두 값을 지워도 된다.
 *
 * 예전에는 누구나 가입할 수 있었다. 같은 이메일의 일반 회원을 관리자로 올릴 때
 * 비밀번호도 새로 정하는 이유는, 그 가입자가 본인이 아닐 수 있기 때문이다.
 */
@Component
@Order(2)
class AdminBootstrap(
    private val memberRepository: MemberRepository,
    private val passwordEncoder: PasswordEncoder,
    @Value("\${ats.admin.email:}") private val email: String,
    @Value("\${ats.admin.password:}") private val password: String,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional
    override fun run(args: ApplicationArguments) {
        if (email.isBlank() && password.isBlank()) return
        requireValid(email, password)
        val member = memberRepository.findByEmail(email.trim())
        when {
            member == null -> memberRepository.save(
                Member(
                    email = email.trim(),
                    password = passwordEncoder.encode(password),
                    name = "관리자",
                    role = ADMIN,
                )
            )
            member.role == ADMIN -> return
            else -> {
                member.role = ADMIN
                member.password = passwordEncoder.encode(password)
            }
        }
        log.info("관리자 계정을 준비했습니다.")
    }

    companion object {
        /** 둘 다 비어 있으면 관리자를 만들지 않으므로 통과한다. */
        fun requireValid(email: String, password: String) {
            if (email.isBlank() && password.isBlank()) return
            require(StartupGuard.isEmail(email.trim()) && password.length in 10..72) {
                "첫 관리자를 만들려면 이메일 형식의 ATS_ADMIN_EMAIL과 10~72자의 ATS_ADMIN_PASSWORD가 모두 필요합니다."
            }
        }
    }
}
