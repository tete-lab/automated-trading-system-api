package com.ats.server.global.security

import org.springframework.security.core.annotation.AuthenticationPrincipal

/** 컨트롤러에서 로그인한 회원 번호를 받는다. */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
@AuthenticationPrincipal(expression = "T(java.lang.Long).valueOf(subject)")
annotation class CurrentMemberId
