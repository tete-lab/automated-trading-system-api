package com.ats.server.domain.trade.entity

/** 거래 모드. MOCK과 LIVE만 키움으로 주문을 보낸다. */
enum class TradeMode(val sendsOrders: Boolean) {
    OFF(false), DRY_RUN(false), MOCK(true), LIVE(true)
}

/** AUTO_ONLY: 자동매매가 산 수량만 판다. ALL: 계좌의 전체 보유를 판다. */
enum class SellScope { AUTO_ONLY, ALL }

/** 골든/데드크로스 기준. SMA: 단기/장기 이동평균, MACD: 추천 메일과 같은 MACD(12,26)/시그널(9). */
enum class CrossBasis { SMA, MACD }

enum class Combine { OR, AND }
enum class OrderType { LIMIT, MARKET }
enum class Side { BUY, SELL }

/** NONE: 신호 없음, CONFLICT: 매수와 매도가 같이 나옴, EXCLUDED: 시세가 부족하거나 믿을 수 없어 판단하지 않음 */
enum class Decision { BUY, SELL, NONE, CONFLICT, EXCLUDED }

/** NONE: 주문할 것이 없음, WAITING: 다음 거래일 주문 대기, ORDERED: 주문 기록이 만들어짐, EXPIRED: 주문 없이 기간이 끝남 */
enum class SignalStatus { NONE, WAITING, ORDERED, EXPIRED }

enum class OrderStatus {
    SENDING,   // DB에 저장했고 보내는 중
    ACCEPTED,  // 증권사가 접수
    PARTIAL,   // 일부 체결
    FILLED,    // 전부 체결 (모의 실행은 바로 이 상태)
    CANCELED,  // 취소됨. 일부 체결 수량이 있을 수 있다
    EXPIRED,   // 장이 끝나 남은 수량이 사라짐
    REJECTED,  // 증권사가 거부
    THROTTLED, // 증권사가 요청이 많다며 받지 않은 것이 확실함. 매도는 다음 실행에서 다시 시도한다
    UNPLACED,  // 토큰 거부나 연결 실패로 매도가 접수되지 않은 것이 확실함. 매도는 다음 실행에서 다시 시도한다
    NOT_SENT,  // 보내지 않았거나 연결되지 않은 것이 확실함
    UNKNOWN;   // 접수 여부를 모름. 다시 보내지 않고 조회로 맞춘다

    /** 앞으로 체결될 수 있어 한도와 중복 검사에서 살아 있는 주문으로 본다. */
    val open: Boolean get() = this == SENDING || this == ACCEPTED || this == PARTIAL || this == UNKNOWN

    companion object {
        /** 접수되지 않은 것이 확실해 매도를 다시 내도 두 번 팔리지 않는 상태 */
        val RETRYABLE = setOf(THROTTLED, UNPLACED)
    }
}
