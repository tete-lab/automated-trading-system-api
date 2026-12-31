package com.ats.server.global.security

import com.ats.server.domain.member.repository.MemberRepository
import jakarta.servlet.DispatcherType
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.SecurityFilterChain

const val ADMIN = "ADMIN"

@Configuration
@EnableMethodSecurity
class SecurityConfig(
    private val memberRepository: MemberRepository,
    @Value("\${ats.swagger.public:false}") private val swaggerPublic: Boolean,
) {
    @Bean
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        http
            // 쿠키가 아니라 Authorization 헤더로만 인증하므로 CSRF 토큰과 세션을 쓰지 않는다.
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .formLogin { it.disable() }
            .httpBasic { it.disable() }
            .logout { it.disable() }
            .authorizeHttpRequests {
                it.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                it.requestMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                if (swaggerPublic) {
                    it.requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").permitAll()
                }
                // 본인 정보와 본인 계좌: 로그인만 하면 된다. (남의 것은 서비스에서 막는다)
                it.requestMatchers("/api/v1/auth/**", "/api/v1/accounts/**", "/api/v1/trade/**").authenticated()
                it.requestMatchers(HttpMethod.GET, "/api/v1/members/*").authenticated()
                // 시세와 종목 조회
                it.requestMatchers(
                    HttpMethod.GET,
                    "/api/v1/stocks/**",
                    "/api/v1/stock-daily/**",
                    "/api/v1/stock-fundamentals/**",
                    "/api/stock/financial-ratio/**",
                ).authenticated()
                // 나머지(시스템 설정, 토큰, 수집 실행, 로그, 데이터 수정)는 관리자만
                it.anyRequest().hasRole(ADMIN)
            }
            .oauth2ResourceServer { server ->
                server.jwt { jwt ->
                    // 권한은 토큰이 아니라 DB에서 읽는다. 권한 변경이나 탈퇴가 바로 반영된다.
                    jwt.jwtAuthenticationConverter { token ->
                        val member = token.subject?.toLongOrNull()
                            ?.let { id -> memberRepository.findById(id).orElse(null) }
                            ?: throw InvalidBearerTokenException("회원을 찾을 수 없습니다.")
                        JwtAuthenticationToken(token, listOf(SimpleGrantedAuthority("ROLE_${member.role}")))
                    }
                }
            }
        return http.build()
    }
}
