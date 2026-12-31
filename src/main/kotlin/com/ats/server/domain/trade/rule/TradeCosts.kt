package com.ats.server.domain.trade.rule

import java.math.BigDecimal

/** 매매할 때 드는 비용. 매수는 수수료, 매도는 수수료와 세금을 뺀다. */
data class TradeCosts(val feeRate: BigDecimal, val sellTaxRate: BigDecimal) {
    /** 살 때 나가는 돈 */
    fun paid(amount: BigDecimal): BigDecimal = amount * (BigDecimal.ONE + feeRate)
    /** 팔 때 들어오는 돈 */
    fun received(amount: BigDecimal): BigDecimal = amount * (BigDecimal.ONE - feeRate - sellTaxRate)

    companion object {
        val NONE = TradeCosts(BigDecimal.ZERO, BigDecimal.ZERO)
    }
}
