package com.ats.server.domain.sysconfig.service

import com.ats.server.domain.sysconfig.dto.SysConfigCreateReq
import com.ats.server.domain.sysconfig.dto.SysConfigRes
import com.ats.server.domain.sysconfig.dto.SysConfigUpdateReq
import com.ats.server.domain.sysconfig.entity.SysConfig
import com.ats.server.domain.sysconfig.repository.SysConfigRepository
import com.ats.server.global.crypto.SecretCipher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
@Transactional(readOnly = true) // 기본적으로 읽기 전용 (성능 최적화)
class SysConfigService(
    private val sysConfigRepository: SysConfigRepository,
    private val cipher: SecretCipher
) {

    // 전체 조회
    fun getAllConfigs(): List<SysConfigRes> {
        return sysConfigRepository.findAll().map(::toRes)
    }

    /** 서버 안에서 실제 값을 쓸 때만 부른다. 컨트롤러 응답에 넣지 않는다. */
    fun getRequiredValue(code: String): String {
        val stored = sysConfigRepository.findById(code).orElse(null)?.configValue
        check(!stored.isNullOrBlank()) { "시스템 설정에 [$code] 값이 없습니다. 관리자 설정에서 등록하세요." }
        return cipher.decrypt(stored)
    }

    // 단건 조회 (비밀값은 가린다)
    fun getConfig(code: String): SysConfigRes {
        val entity = sysConfigRepository.findById(code)
            .orElseThrow { IllegalArgumentException("해당 설정 코드가 존재하지 않습니다: $code") }

        return toRes(entity)
    }


    // 생성
    @Transactional // 쓰기 작업 허용
    fun createConfig(req: SysConfigCreateReq): String {
        if (sysConfigRepository.existsById(req.configCode)) {
            throw IllegalStateException("이미 존재하는 설정 코드입니다: ${req.configCode}")
        }

        val sysConfig = SysConfig(
            configCode = req.configCode,
            configValue = toStored(req.configCode, req.configValue),
            descTxt = req.descTxt
        )
        sysConfigRepository.save(sysConfig)
        return sysConfig.configCode
    }

    // 수정
    @Transactional
    fun updateConfig(code: String, req: SysConfigUpdateReq): String {
        val entity = sysConfigRepository.findById(code)
            .orElseThrow { IllegalArgumentException("해당 설정 코드가 존재하지 않습니다: $code") }

        // Dirty Checking (JPA 변경 감지) 이용
        // 비밀값은 화면에 보이지 않으므로, 값 없이 저장하면 기존 값을 유지한다.
        val newValue = if (isSecret(code) && req.configValue.isNullOrBlank()) entity.configValue
        else toStored(code, req.configValue)
        entity.update(newValue, req.descTxt)

        return entity.configCode
    }

    // 삭제
    @Transactional
    fun deleteConfig(code: String) {
        if (!sysConfigRepository.existsById(code)) {
            throw IllegalArgumentException("삭제할 설정이 존재하지 않습니다.")
        }
        sysConfigRepository.deleteById(code)
    }

    private fun toStored(code: String, value: String?): String? =
        if (isSecret(code) && !value.isNullOrBlank()) cipher.encryptInput(value.trim()) else value

    private fun toRes(entity: SysConfig): SysConfigRes {
        val secret = isSecret(entity.configCode)
        return SysConfigRes(
            configCode = entity.configCode,
            configValue = if (secret) null else entity.configValue,
            descTxt = entity.descTxt,
            updatedAt = entity.updatedAt.toString(),
            secret = secret,
            hasValue = !entity.configValue.isNullOrBlank()
        )
    }

    companion object {
        private val SECRET_CODE = Regex("KEY|SECRET|TOKEN|PASS|PWD|CREDENTIAL", RegexOption.IGNORE_CASE)

        /** 이름으로 비밀값을 구분한다. (예: MAIN_KIS_APP_KEY, KRX_API_KEY) */
        fun isSecret(code: String): Boolean = SECRET_CODE.containsMatchIn(code)
    }

}