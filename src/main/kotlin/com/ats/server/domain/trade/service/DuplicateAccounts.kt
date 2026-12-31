package com.ats.server.domain.trade.service

import com.ats.server.domain.account.entity.MemberAccount
import com.ats.server.domain.account.repository.MemberAccountRepository
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.repository.TradeSettingRepository
import org.springframework.stereotype.Component

/** 계좌번호의 앞 8자리. 키움은 뒤에 계좌 종류 2자리를 붙이는데, 등록할 때 빼고 적을 수도 있다. */
fun accountNumber(value: String): String = value.filter { it.isLetterOrDigit() }.take(8)

/** 같은 키움 계좌나 앱 키가 (다른 회원에게라도) 여러 번 등록되어 주문이 두 번 나가는 것을 막는다. */
@Component
class DuplicateAccounts(private val accounts: MemberAccountRepository, private val settings: TradeSettingRepository) {

    /** 같은 키움 계좌로 보이면서 주문하는 모드가 켜진 다른 등록 */
    fun sendingWith(account: MemberAccount): List<MemberAccount> {
        val ids = settings.findAllByModeIn(TradeMode.entries.filter { it.sendsOrders }).map { it.accountId }.filter { it != account.memberAccountId }
        return accounts.findAllById(ids).filter {
            it.isActive == "Y" && it.isVirtual == account.isVirtual &&
                (accountNumber(it.accountNum) == accountNumber(account.accountNum) || (!it.apiKey.isNullOrBlank() && it.apiKey == account.apiKey))
        }
    }
}
