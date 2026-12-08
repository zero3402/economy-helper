package io.saiden.economyhelper.stock.application;

import io.saiden.economyhelper.stock.domain.StockQuote;

/**
 * 일봉을 <b>어느 경로로 물을지</b> — 화면에 쓰는 값이 아니라 조회 열쇠다.
 *
 * <p>{@link StockQuote}에는 이것이 없다(화면이 안 쓴다). 그런데 차트를 그리려면 필요하고,
 * 아는 자리는 조회한 곳까지다. 셋을 한 타입으로 묶는 이유는 <b>검색과 브리핑이 갈리지 않게</b>
 * 하려는 것이다.
 *
 * @param kind 어느 시장·어느 엔드포인트인가
 * @param key  그 경로가 요구하는 열쇠. 국내 종목은 종목코드({@code 005930}), 국내 지수는
 *             <b>이름</b>({@code 코스피} — 업종코드는 설정 표가 안다), 미국은 심볼
 *             ({@code AAPL}·{@code ^IXIC})
 */
public record Series(Kind kind, String key) {

    public enum Kind { DOMESTIC_STOCK, DOMESTIC_INDEX, US }

    public static Series domesticStock(String code) {
        return new Series(Kind.DOMESTIC_STOCK, code);
    }

    public static Series domesticIndex(String name) {
        return new Series(Kind.DOMESTIC_INDEX, name);
    }

    public static Series us(String symbol) {
        return new Series(Kind.US, symbol);
    }
}
