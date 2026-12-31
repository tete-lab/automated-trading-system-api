package com.ats.server.global.security

import com.nimbusds.jose.jwk.source.ImmutableSecret
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtEncoder
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

private const val ISSUER = "ats-api"

@Configuration
class JwtConfig(@Value("\${jwt.secret:}") secret: String) {

    private val key: SecretKey

    init {
        requireValidSecret(secret)
        key = SecretKeySpec(secret.toByteArray(), "HmacSHA256")
    }

    @Bean
    fun jwtEncoder(): JwtEncoder = NimbusJwtEncoder(ImmutableSecret(key))

    @Bean
    fun jwtDecoder(): JwtDecoder =
        NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build().apply {
            setJwtValidator(DelegatingOAuth2TokenValidator(JwtValidators.createDefaultWithIssuer(ISSUER)))
        }

    companion object {
        fun requireValidSecret(secret: String) =
            require(secret.toByteArray().size >= 32) { "JWT_SECRET은 32자 이상이어야 합니다. (만드는 방법: openssl rand -hex 32)" }
    }
}

data class IssuedJwt(val value: String, val expiresAt: Instant)

@Service
class JwtService(private val encoder: JwtEncoder) {

    fun issue(memberId: Long): IssuedJwt {
        val now = Instant.now()
        val expiresAt = now.plus(LIFETIME)
        val claims = JwtClaimsSet.builder()
            .issuer(ISSUER)
            .subject(memberId.toString())
            .issuedAt(now)
            .expiresAt(expiresAt)
            .build()
        val header = JwsHeader.with(MacAlgorithm.HS256).build()
        return IssuedJwt(encoder.encode(JwtEncoderParameters.from(header, claims)).tokenValue, expiresAt)
    }

    companion object {
        private val LIFETIME: Duration = Duration.ofHours(8)
    }
}
