package com.ats.server.domain.token.repository

import com.ats.server.domain.token.entity.Token
import org.springframework.data.jpa.repository.JpaRepository

interface TokenRepository : JpaRepository<Token, Long> {
    // 최신 토큰 순으로 정렬하여 첫 번째 값 조회
    // 증권사(apiName)와 주인(계좌 또는 시스템)이 모두 맞아야 한다. 하나만 맞는 토큰을 쓰면 다른 증권사나 계좌의 토큰이 섞인다.
    fun findAllByApiNameAndAccountIdOrderByCreatedAtDesc(apiName: String, accountId: Long): List<Token>
    fun findFirstByApiNameAndMemberIdIsNullOrderByCreatedAtDesc(apiName: String): Token?
}
