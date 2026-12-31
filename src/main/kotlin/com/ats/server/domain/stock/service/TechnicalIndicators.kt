package com.ats.server.domain.stock.service

/** 추천 메일과 자동매매가 같이 쓰는 지표 계산. 가격은 오래된 것부터 최근 순서로 넣는다. */
object TechnicalIndicators {

    // 1. SMA (단순 이동평균)
    fun sma(prices: List<Double>, period: Int): Double? {
        if (prices.size < period) return null
        // 마지막 날짜 기준 period 만큼 잘라서 평균
        return prices.takeLast(period).average()
    }

    // 2. EMA (지수 이동평균) - Python ewm(adjust=False) 로직
    fun ema(prices: List<Double>, period: Int): Double? {
        if (prices.size < period) return null

        val alpha = 2.0 / (period + 1.0)
        var ema = prices[0] // 초기값은 첫 데이터 (혹은 SMA로 시작하기도 함)

        // 전체 데이터를 순회하며 EMA 누적 계산
        for (i in 1 until prices.size) {
            ema = (prices[i] * alpha) + (ema * (1 - alpha))
        }
        return ema
    }

    // List 전체의 EMA 시리즈를 반환 (MACD 계산 시 필요)
    fun emaSeries(prices: List<Double>, period: Int): List<Double> {
        if (prices.isEmpty()) return emptyList()

        val alpha = 2.0 / (period + 1.0)
        val result = ArrayList<Double>()

        // 첫 데이터로 초기화 (SMA로 시작하는 경우도 있으나, 여기선 첫 값 사용)
        var ema = prices[0]
        result.add(ema)

        for (i in 1 until prices.size) {
            ema = (prices[i] * alpha) + (ema * (1 - alpha))
            result.add(ema)
        }
        return result
    }

    // 3. RSI (상대강도지수) - 단순평균 방식(Cutler). 많은 차트가 쓰는 Wilder 방식과 값이 다르다.
    fun rsi(prices: List<Double>, period: Int): Double? {
        if (prices.size <= period) return null

        // 등락폭 계산
        val deltas = prices.zipWithNext { a, b -> b - a } // b가 오늘, a가 어제

        // 최근 period 기간의 상승폭/하락폭 평균 (SMA 방식)
        val relevantDeltas = deltas.takeLast(period)

        val gains = relevantDeltas.map { if (it > 0) it else 0.0 }.average()
        val losses = relevantDeltas.map { if (it < 0) -it else 0.0 }.average()

        if (gains == 0.0 && losses == 0.0) return 50.0 // 가격 변화가 없으면 과열도 침체도 아니다
        if (losses == 0.0) return 100.0 // 하락이 없으면 RSI 100

        val rs = gains / losses
        return 100.0 - (100.0 / (1.0 + rs))
    }

    // 4. MACD & Signal
    /**
     * MACD, Signal, 그리고 Cross 여부를 계산
     * Return: Triple(Macd값, Signal값, CrossType)
     * CrossType: 1(Golden), -1(Dead), 0(None)
     */
    fun macd(prices: List<Double>): Triple<Double?, Double?, Int> {
        // MACD를 구하기 위한 최소 데이터 개수 체크 (26일 + Signal용 1일 이상 권장)
        if (prices.size < 26) return Triple(null, null, 0)

        // 1. 전체 기간에 대한 EMA 시리즈 생성
        val ema12Series = emaSeries(prices, 12)
        val ema26Series = emaSeries(prices, 26)

        // 2. MACD Series = EMA12 - EMA26
        // (zip을 이용해 같은 인덱스끼리 뺌)
        val macdSeries = ema12Series.zip(ema26Series) { e12, e26 -> e12 - e26 }

        // 3. Signal Series = MACD Series의 9일 EMA
        val signalSeries = emaSeries(macdSeries, 9)

        // 데이터 개수 안전 장치
        if (macdSeries.isEmpty() || signalSeries.isEmpty()) {
            return Triple(null, null, 0)
        }

        // 4. 오늘(마지막) 값
        val currMacd = macdSeries.last()
        val currSignal = signalSeries.last()

        // 5. 크로스 체크 (데이터가 2개 이상일 때만 가능)
        var crossType = 0 // 0: 없음, 1: 골든, -1: 데드

        if (macdSeries.size >= 2 && signalSeries.size >= 2) {
            val prevMacd = macdSeries[macdSeries.lastIndex - 1]
            val prevSignal = signalSeries[signalSeries.lastIndex - 1]

            // 골든 크로스: 어제는 MACD가 시그널 아래, 오늘은 위
            if (prevMacd < prevSignal && currMacd > currSignal) {
                crossType = 1
            }
            // 데드 크로스: 어제는 MACD가 시그널 위, 오늘은 아래
            else if (prevMacd > prevSignal && currMacd < currSignal) {
                crossType = -1
            }
        }

        return Triple(currMacd, currSignal, crossType)
    }
}
