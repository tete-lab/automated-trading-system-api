package com.ats.server.domain.trade.controller

import com.ats.server.domain.trade.dto.BrokerOrderRes
import com.ats.server.domain.trade.dto.LinkReq
import com.ats.server.domain.trade.dto.ChartRes
import com.ats.server.domain.trade.dto.DashboardRes
import com.ats.server.domain.trade.dto.HistoryRes
import com.ats.server.domain.trade.dto.LogRes
import com.ats.server.domain.trade.dto.MessageRes
import com.ats.server.domain.trade.dto.ModeChangeReq
import com.ats.server.domain.trade.dto.ResumeReq
import com.ats.server.domain.trade.dto.SignalsRes
import com.ats.server.domain.trade.dto.TradeSettingDto
import com.ats.server.domain.trade.service.BrokerSyncService
import com.ats.server.domain.trade.service.KisMarketService
import com.ats.server.domain.trade.service.SignalService
import com.ats.server.domain.trade.service.TradeControlService
import com.ats.server.domain.trade.service.TradeQueryService
import com.ats.server.domain.trade.service.tradeState
import com.ats.server.global.error.BadRequestException

import com.ats.server.global.security.CurrentMemberId
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate
import java.time.temporal.ChronoUnit

@Tag(name = "04. 자동매매 (Trade)", description = "로그인한 회원 본인 계좌의 자동매매 설정과 현황")
@RestController
@RequestMapping("/api/v1/trade/accounts/{accountId}")
class TradeController(
    private val control: TradeControlService,
    private val query: TradeQueryService,
    private val signals: SignalService,
    private val broker: BrokerSyncService,
    private val market: KisMarketService,
) {
    @Operation(summary = "자동매매 현황", description = "저장된 값만 보여줍니다. 증권사를 부르지 않습니다.")
    @GetMapping
    fun dashboard(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long): DashboardRes =
        query.dashboard(control.findMine(memberId, accountId))

    @Operation(summary = "분석 대상과 신호")
    @GetMapping("/signals")
    fun signals(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long): SignalsRes {
        control.findMine(memberId, accountId)
        return query.signals(accountId)
    }

    @Operation(summary = "주문과 체결 내역", description = "최대 1년")
    @GetMapping("/history")
    fun history(
        @Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long,
        @RequestParam from: LocalDate, @RequestParam to: LocalDate,
    ): HistoryRes {
        control.findMine(memberId, accountId)
        return query.history(accountId, from, checkedEnd(from, to))
    }

    @Operation(summary = "주문 시도와 거부 기록", description = "최근 100건")
    @GetMapping("/logs")
    fun logs(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long): List<LogRes> {
        control.findMine(memberId, accountId)
        return query.logs(accountId)
    }

    @Operation(summary = "종목 차트에 겹칠 신호와 체결")
    @GetMapping("/chart/{stockCode}")
    fun chart(
        @Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @PathVariable stockCode: String,
        @RequestParam from: LocalDate, @RequestParam to: LocalDate,
    ): ChartRes {
        control.findMine(memberId, accountId)
        return query.chart(accountId, stockCode, from, checkedEnd(from, to))
    }

    @Operation(summary = "설정 저장", description = "저장한 기준으로 최근 기준일을 다시 분석합니다. 분석하지 못하면 이유를 돌려줍니다.")
    @PutMapping("/setting")
    fun updateSetting(
        @Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @Valid @RequestBody req: TradeSettingDto,
    ): MessageRes {
        control.updateSetting(memberId, accountId, req)
        return MessageRes(
            try {
                "저장하고 ${signals.analyze(accountId)}종목을 다시 분석했습니다."
            } catch (e: BadRequestException) {
                "저장했습니다. 분석은 하지 못했습니다: ${e.message}"
            }
        )
    }

    @Operation(summary = "거래 모드 변경", description = "LIVE는 서버의 ATS_LIVE_TRADING_ENABLED와 계좌번호 입력이 모두 필요합니다.")
    @PostMapping("/mode")
    fun changeMode(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @RequestBody req: ModeChangeReq) =
        control.changeMode(memberId, accountId, req.mode, req.confirmAccountNum)

    @Operation(summary = "즉시 정지", description = "새 주문을 막습니다. 이미 접수된 주문은 취소하지 않습니다.")
    @PostMapping("/stop")
    fun stop(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long) = control.stop(memberId, accountId)

    @Operation(summary = "정지 해제")
    @PostMapping("/resume")
    fun resume(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @RequestBody req: ResumeReq) =
        control.resume(memberId, accountId, req.confirmAccountNum)

    @Operation(summary = "키움 잔고와 주문 가져오기", description = "조회만 합니다.")
    @PostMapping("/sync")
    fun sync(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long): DashboardRes {
        val account = control.findMine(memberId, accountId)
        if (!account.tradeState().hasKeys) throw BadRequestException("설정에서 키움 API 키를 먼저 등록하세요.")
        broker.sync(accountId)
        return query.dashboard(account)
    }

    @Operation(summary = "신호 다시 분석", description = "주문은 하지 않습니다.")
    @PostMapping("/analyze")
    fun analyze(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long): SignalsRes {
        control.findMine(memberId, accountId)
        control.settingOf(accountId)
        market.refreshCalendar()
        signals.analyze(accountId)
        return query.signals(accountId)
    }

    @Operation(summary = "자동매매 주문 취소")
    @PostMapping("/orders/{orderId}/cancel")
    fun cancel(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @PathVariable orderId: Long) =
        MessageRes(control.cancel(memberId, accountId, orderId))

    @Operation(summary = "확인 필요 주문에 연결할 수 있는 키움 주문")
    @GetMapping("/orders/{orderId}/candidates")
    fun linkCandidates(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @PathVariable orderId: Long): List<BrokerOrderRes> =
        control.linkCandidates(memberId, accountId, orderId).map { query.toRes(it, auto = false) }

    @Operation(summary = "확인 필요 주문을 키움 주문번호에 연결")
    @PostMapping("/orders/{orderId}/link")
    fun link(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @PathVariable orderId: Long, @RequestBody req: LinkReq) =
        MessageRes(control.link(memberId, accountId, orderId, req.orderNo))

    @Operation(summary = "멈춘 종목을 자동매매에서 제외", description = "매도 대상이 ALL이어도 다시 허용하기 전에는 지금 가진 수량을 자동으로 팔지 않고, 자동매매가 새로 산 수량만 팝니다.")
    @PostMapping("/positions/{stockCode}/release")
    fun releasePosition(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @PathVariable stockCode: String) =
        control.releasePosition(memberId, accountId, stockCode)

    @Operation(summary = "제외한 종목의 직접 산 주식도 다시 자동 매도 허용", description = "매도 대상이 ALL일 때만 받습니다.")
    @PostMapping("/positions/{stockCode}/allow-sell")
    fun allowSell(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @PathVariable stockCode: String) =
        control.allowSell(memberId, accountId, stockCode)

    @Operation(summary = "확인 필요 주문을 접수되지 않은 것으로 처리", description = "키움 내역을 다시 읽어 비슷한 주문이 있으면 거절합니다.")
    @PostMapping("/orders/{orderId}/not-placed")
    fun confirmNotPlaced(@Parameter(hidden = true) @CurrentMemberId memberId: Long, @PathVariable accountId: Long, @PathVariable orderId: Long) =
        control.confirmNotPlaced(memberId, accountId, orderId)

    private fun checkedEnd(from: LocalDate, to: LocalDate): LocalDate {
        if (ChronoUnit.DAYS.between(from, to) !in 0..366) throw BadRequestException("기간은 최대 1년입니다.")
        return to
    }
}
