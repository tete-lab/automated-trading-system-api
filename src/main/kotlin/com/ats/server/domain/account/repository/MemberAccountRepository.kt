package com.ats.server.domain.account.repository

import com.ats.server.domain.account.entity.MemberAccount
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query

interface MemberAccountRepository : JpaRepository<MemberAccount, Long> {
    // 특정 회원의 계좌 목록 조회
    fun findAllByMemberMemberId(memberId: Long): List<MemberAccount>

    // 키를 바꾸는 일과 토큰을 발급하는 일이 겹치지 않게 계좌 행을 잠근다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM MemberAccount a WHERE a.memberAccountId = :accountId")
    fun lock(accountId: Long): MemberAccount?

    // 본인 계좌인지 함께 확인한다.
    fun findByMemberAccountIdAndMemberMemberId(memberAccountId: Long, memberId: Long): MemberAccount?
}