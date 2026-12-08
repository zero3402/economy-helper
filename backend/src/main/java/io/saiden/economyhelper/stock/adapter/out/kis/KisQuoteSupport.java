package io.saiden.economyhelper.stock.adapter.out.kis;

import io.saiden.economyhelper.infrastructure.kis.KisHeaders;
import io.saiden.economyhelper.shared.domain.Price;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.web.util.UriBuilder;

/**
 * 국내 시세({@link KisDomesticQuotes})와 미국 시세({@link KisUsQuotes})가 함께 쓰는 것 —
 * 일자별 차트 창, 값의 기준(실시간인가 종가인가), 빈 값 판정.
 */
final class KisQuoteSupport {

    /**
     * 차트용 창. 거래일 열나흘이면 주말이 넷이고 연휴가 끼므로 달력 사흘 남짓을 더 얹는다.
     */
    private static final int SERIES_LOOKBACK_DAYS = 25;

    private final Clock clock;

    KisQuoteSupport(Clock clock) {
        this.clock = clock;
    }

    /**
     * 일자별 차트 셋(국내 종목·국내 지수·해외지수)의 공통 파라미터 — 창은 {@link #SERIES_LOOKBACK_DAYS}다.
     * 거래일 열나흘을 담으려면 주말 넷과 연휴를 넘겨야 한다. 시세도 이 창으로 불러 {@code output2}로
     * 차트 캐시를 미리 채운다.
     */
    UriBuilder chartWindow(UriBuilder uri, String path, String market, String code) {
        return uri.path(path)
                .queryParam("FID_COND_MRKT_DIV_CODE", market)
                .queryParam("FID_INPUT_ISCD", code)
                .queryParam("FID_INPUT_DATE_1", KisHeaders.daysAgo(clock, SERIES_LOOKBACK_DAYS))
                .queryParam("FID_INPUT_DATE_2", KisHeaders.today(clock))
                .queryParam("FID_PERIOD_DIV_CODE", "D");
    }

    /**
     * 값의 기준 — <b>마지막 거래일이 그 시장의 오늘이 아니면 종가다.</b> 주말·휴일·개장 전에 KIS는 마지막 거래일
     * 종가를 현재가 자리에 준다. 그 값에 읽은 시각을 찍고 실시간이라 하면 낡은 값을 신선하게 꾸미는 셈이다.
     * 날짜를 모르면 지금까지처럼 실시간으로 둔다 — 모른다고 낡았다고 단정하지 않는다.
     */
    Basis basisOf(LocalDate latest, ZoneId market) {
        return KisHeaders.closedBefore(latest, clock, market)
                ? new Basis(KisHeaders.startOfDay(latest), false)
                : new Basis(clock.instant(), true);
    }

    record Basis(Instant at, boolean live) {}

    /**
     * {@code rt_cd}가 0인데 값이 비어 오는 경우 — <b>없는 종목코드·없는 지수 심볼</b>이 그렇다.
     *
     * <p>판단은 {@link Price}가 한다.
     *
     * <p>⚠️ <b>{@link KisStockApi.Unsupported}로 던진다.</b> {@code rt_cd=0}에 값이 비어 온 것은 KIS가 모르는
     * 것이다. 평범한 {@code IllegalStateException}이면 없는 코드를 열 번 검색하는 것으로
     * {@code kisStock} 브레이커가 열려 KIS 전체가 60초 죽는다. 닿는 길이 실제로 있다: LLM이
     * {@code market}을 빼면 <b>미국 티커가 국내 경로로</b> 들어와 여기서 터진다.
     */
    static Price require(BigDecimal price, String what) {
        return Price.of(price).orElseThrow(
                () -> new KisStockApi.Unsupported("KIS " + what + " 응답에 값이 없습니다: " + price));
    }
}
