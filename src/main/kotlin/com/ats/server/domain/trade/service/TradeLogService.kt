package com.ats.server.domain.trade.service

import com.ats.server.domain.trade.entity.Side
import com.ats.server.domain.trade.entity.TradeLog
import com.ats.server.domain.trade.entity.TradeMode
import com.ats.server.domain.trade.entity.TradeSignal
import com.ats.server.domain.trade.repository.TradeLogRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDateTime

@Service
class TradeLogService(private val logs: TradeLogRepository, private val clock: Clock) {

    @Transactional
    fun event(accountId: Long, mode: TradeMode, code: String, message: String, stockCode: String? = null) {
        val now = LocalDateTime.now(clock)
        logs.save(TradeLog(accountId = accountId, mode = mode, logDate = now.toLocalDate(), stockCode = stockCode, code = code, message = message.take(500), firstAt = now, lastAt = now))
    }

    /** 종목마다 그 기록이 마지막으로 남은 시각 */
    fun lastByStock(accountId: Long, code: String): Map<String, LocalDateTime> =
        logs.findAllByAccountIdAndCode(accountId, code).filter { it.stockCode != null }.groupBy { it.stockCode!! }.mapValues { (_, rows) -> rows.maxOf { it.lastAt } }

    /** 신호에 대한 주문 시도와 거부 이유. 1분마다 같은 이유로 막히면 새 줄 대신 횟수를 올린다. */
    @Transactional
    fun signal(signal: TradeSignal, mode: TradeMode, side: Side, code: String, message: String) {
        val now = LocalDateTime.now(clock)
        val same = logs.findFirstBySignalIdAndLogDateAndModeAndCode(signal.id!!, now.toLocalDate(), mode, code)
        if (same != null) {
            same.repeatCount++
            same.message = message.take(500)
            same.lastAt = now
            logs.save(same)
        } else {
            logs.save(
                TradeLog(
                    accountId = signal.accountId, mode = mode, logDate = now.toLocalDate(), signalId = signal.id, stockCode = signal.stockCode,
                    side = side, code = code, message = message.take(500), firstAt = now, lastAt = now,
                )
            )
        }
    }
}
