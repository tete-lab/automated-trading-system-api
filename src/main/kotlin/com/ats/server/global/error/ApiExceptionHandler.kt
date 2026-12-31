package com.ats.server.global.error

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.server.ResponseStatusException

data class ErrorRes(val message: String)

/** 화면에 보여줄 수 있는 오류만 이유를 알려준다. 나머지는 기본 500 응답이고 자세한 내용은 서버 로그에만 남는다. */
@RestControllerAdvice
class ApiExceptionHandler {

    @ExceptionHandler(ResponseStatusException::class)
    fun handle(e: ResponseStatusException) =
        ResponseEntity.status(e.statusCode).body(ErrorRes(e.reason ?: "요청을 처리할 수 없습니다."))

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun handle(e: MethodArgumentNotValidException) =
        ResponseEntity.badRequest().body(
            ErrorRes(e.bindingResult.fieldErrors.joinToString(" ") { it.defaultMessage ?: "${it.field} 값을 확인하세요." })
        )

    @ExceptionHandler(BadRequestException::class)
    fun handle(e: BadRequestException) =
        ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ErrorRes(e.message!!))
}

/** 요청한 사람이 고칠 수 있는 오류. 메시지가 그대로 화면에 나가므로 비밀값을 넣지 않는다. */
class BadRequestException(message: String) : IllegalArgumentException(message)
