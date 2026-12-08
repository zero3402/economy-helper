package io.saiden.economyhelper.stock.application;

import io.saiden.economyhelper.stock.domain.StockOutlook;
import io.saiden.economyhelper.stock.domain.StockQuote;

/**
 * 시세 하나에 <b>전망을 붙인 것</b> — 전망은 {@code null}일 수 있다.
 *
 * <p>왜 {@link StockQuote}에 필드를 더하지 않았나. 그쪽은 <b>1분 캐시</b>이고 전망은
 * <b>12시간</b>이다. 한 항목으로 묶으면 하루에 한 번 바뀌는 값을 1분마다 다시 받게 되고
 * (60배), {@code kis-quote}는 {@code TypeReference<StockQuote>}로 타입이 못 박혀 있어
 * 다른 모양을 담으면 <b>쓸 때는 넘어가고 읽을 때 깨진다</b>.
 */
public record Answer(StockQuote quote, StockOutlook outlook, Series series) {

    /**
     * 전망도 일봉 열쇠도 없는 것 — <b>이름 검색</b>이 그렇다.
     *
     * <p>공공데이터포털 이름 검색 결과에서 코드를 쓰지 않는다(주식 API는 코드를 안 주고, ETF API는
     * 주지만 그 경로는 KIS 색인이 실패한 뒤에만 오므로 코드가 있어도 1순위로 되짚지 않는다) — 그래서 전망도 차트도 붙일 열쇠가
     * 없다. 그때는 값만 나가고 그 둘이 빠진다 — 보충이지 폴백이 아니다.
     */
    public static Answer of(StockQuote quote) {
        return new Answer(quote, null, null);
    }
}
