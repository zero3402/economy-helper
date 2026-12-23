package io.saiden.economyhelper.stock.adapter.out.kis;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.client.WireMock;
import io.saiden.economyhelper.config.EconomyHelperProperties.Index;
import io.saiden.economyhelper.config.EconomyHelperProperties.KisIndex;
import io.saiden.economyhelper.config.EconomyHelperProperties.UsSymbol;
import io.saiden.economyhelper.infrastructure.kis.KisFixtures;
import io.saiden.economyhelper.infrastructure.kis.KisHeaders;
import io.saiden.economyhelper.infrastructure.kis.KisThrottle;
import io.saiden.economyhelper.stock.application.port.out.StockClient;
import io.saiden.economyhelper.stock.domain.StockQuote;
import io.saiden.economyhelper.stock.domain.StockSource;
import io.saiden.economyhelper.testsupport.TestProperties;
import io.saiden.economyhelper.testsupport.WireMockTest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 실제로 호출해 확인한 KIS 시세의 성질을 고정한다(2026-08-18, 모의 계정).
 *
 * <p>스텁 본문은 그날 실제로 받은 응답을 줄인 것이다 — 필드 이름과 값이 그대로다.
 * 그래서 여기가 초록이면 파서가 <b>실물</b>을 읽는다는 뜻이다.
 *
 * <p>잠그려는 것은 네 경로의 성공이 아니라 <b>서로 다르다는 사실</b>이다: 지수만 등락률
 * 필드 이름이 다르고, 지수 이름은 {@code "종합"}으로 오며, 미국 종목에는 달러 등락률이
 * 아예 없다. 하나라도 놓치면 값이 조용히 사라지거나 틀린 값이 화면에 나간다.
 */
class KisStockApiTest extends WireMockTest {

    private static final String STOCK_PATH =
            "/uapi/domestic-stock/v1/quotations/inquire-daily-itemchartprice";
    private static final String INDEX_PATH =
            "/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice";
    private static final String US_STOCK_PATH = "/uapi/overseas-price/v1/quotations/price-detail";
    private static final String US_STOCK_SERIES_PATH =
            "/uapi/overseas-price/v1/quotations/dailyprice";
    private static final String US_INDEX_PATH =
            "/uapi/overseas-price/v1/quotations/inquire-daily-chartprice";

    /**
     * {@code PATH}에 {@code EXCD=NYS}로 물은 실측 응답을 줄인 것(2026-08-21, 모의).
     *
     * <p>줄이면서도 <b>필드 이름과 값은 그대로 둔다</b> — {@code xymd}·{@code clos}가 지수
     * 경로의 {@code stck_bsop_date}·{@code ovrs_nmix_prpr}와 다르다는 것이 이 픽스처의 요점이고,
     * {@code clos}가 소수 넷째 자리까지 온다는 것도 실물이다({@code zdiv:"4"}).
     * {@code rsym}이 {@code DNYSPATH}인 것이 거래소·심볼이 맞았다는 응답 쪽 증거다.
     */
    private static final String US_STOCK_SERIES_BODY = """
            {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
             "output1":{"rsym":"DNYSPATH","zdiv":"4","nrec":"100"},
             "output2":[{"xymd":"20260821","clos":"15.9200","open":"15.9100"},
                        {"xymd":"20260819","clos":"15.7800","open":"15.7000"}]}""";

    /** {@link #US_STOCK_SERIES_BODY}를 받은 날(뉴욕 2026-08-21 금요일) 장 마감 뒤 — 그 전 시계로는 봉이 미래라 빠진다. */
    private static final Instant AFTER_US_SERIES = Instant.parse("2026-08-22T11:00:00Z");

    /**
     * 뉴욕 정규장 중(2026-08-19 수 13:00 EDT) — 거래소 탐색·등락률처럼 시각과 무관한 테스트용. 장 밖이면 종가를 확인하려고
     * 일봉을 받고, 못 받으면 던진다.
     */
    private static final Instant US_MID_SESSION = Instant.parse("2026-08-19T17:00:00Z");

    /** 거래소가 틀렸을 때 — <b>에러가 아니라 빈 배열</b>이다. */
    private static final String EMPTY_SERIES_BODY =
            "{\"rt_cd\":\"0\",\"msg_cd\":\"MCA00000\",\"msg1\":\"정상처리 되었습니다.\","
                    + "\"output1\":{\"rsym\":\"\",\"zdiv\":\"4\",\"nrec\":\"0\"},\"output2\":[]}";

    /** KST 2026-08-18 17:00. */
    private static final Instant NOW = Instant.parse("2026-08-18T08:00:00Z");

    private static final Index KOSPI = new Index("코스피", "0001");
    private static final UsSymbol NASDAQ = new UsSymbol("^IXIC", "나스닥");
    private static final UsSymbol APPLE = new UsSymbol("AAPL", "애플");
    private static final KisIndex NASDAQ_KIS = new KisIndex("^IXIC", "COMP");

    private KisStockApi api;
    private RememberingCache exchanges;
    private KisFixtures.FixedToken tokens;

    @BeforeEach
    void resetAndBuild() {
        exchanges = new RememberingCache();
        api = apiWith(List.of(KOSPI), List.of(NASDAQ_KIS));
    }

    /**
     * 표는 둘이다 — 국내 지수(업종코드)와 미국 지수(KIS 심볼). <b>미국 종목은 표에 없다</b>:
     * 거래소를 스스로 찾기 때문이다.
     */
    private KisStockApi apiWith(List<Index> indices, List<KisIndex> usIndices) {
        return apiWith(indices, usIndices, null);
    }

    private KisStockApi apiWith(List<Index> indices, List<KisIndex> usIndices,
                                org.springframework.cache.CacheManager caches) {
        return apiWith(indices, usIndices, caches, NOW);
    }

    /** 시각만 다른 판 — 값의 기준(실시간·종가)은 시계로 가른다. */
    private KisStockApi apiAt(Instant now) {
        return apiWith(List.of(KOSPI), List.of(NASDAQ_KIS), null, now);
    }

    private KisStockApi apiWith(List<Index> indices, List<KisIndex> usIndices,
                                org.springframework.cache.CacheManager caches, Instant now) {
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        tokens = new KisFixtures.FixedToken(clock);
        return new KisStockApi(KisFixtures.call(server.baseUrl(), tokens), clock,
                TestProperties.builder()
                        .indices(indices)
                        .kisUsIndices(usIndices)
                        .build(),
                // 간격을 지키는 문은 KisFixtures.call이 열어 둔다 — 규칙은 KisThrottleTest가 따로 본다
                exchanges, caches);
    }

    /** Redis 대신 메모리에 기억한다 — 규칙만 본다. */
    private static final class RememberingCache extends KisExchangeCache {
        private final java.util.Map<String, String> remembered = new java.util.HashMap<>();

        private RememberingCache() {
            super(null);
        }

        @Override
        String of(String symbol) {
            return remembered.get(symbol);
        }

        @Override
        void remember(String symbol, String exchange) {
            remembered.put(symbol, exchange);
        }
    }

    private void stub(String path, String body) {
        server.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    /** 삼성전자 실측 응답을 줄인 것. */
    private void stubStock() {
        stub(STOCK_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output1":{"prdy_ctrt":"-2.19","stck_prdy_clpr":"274500","hts_kor_isnm":"삼성전자",
                            "stck_prpr":"268500","stck_shrn_iscd":"005930","per":"40.90"},
                 "output2":[{"stck_bsop_date":"20260818","stck_clpr":"268500"}]}
                """);
    }

    /**
     * 코스피 실측 응답을 줄인 것. <b>{@code prdy_ctrt}가 아예 없다</b> — 그게 핵심이다.
     * 2026-08-19 코스닥 실호출에서도 {@code prdy_ctrt}는 {@code null}이고
     * {@code bstp_nmix_prdy_ctrt}만 {@code 0.54}로 왔다.
     */
    private void stubIndex() {
        stub(INDEX_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output1":{"bstp_nmix_prdy_vrss":"-108.11","bstp_nmix_prdy_ctrt":"-1.55",
                            "hts_kor_isnm":"종합","bstp_nmix_prpr":"6869.83","bstp_cls_code":"0001"},
                 "output2":[{"stck_bsop_date":"20260818","bstp_nmix_prpr":"6869.83"}]}
                """);
    }

    /** dailyprice 응답 — 날짜만 다른 두 행. 종가일은 이 마지막 날짜에서 나온다. */
    private static String usSeriesBody(String latest, String before) {
        return """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output1":{"rsym":"DNASAAPL","zdiv":"4","nrec":"100"},
                 "output2":[{"xymd":"%s","clos":"306.1900","open":"305.0000"},
                            {"xymd":"%s","clos":"300.0000","open":"299.0000"}]}""".formatted(latest, before);
    }

    /** 애플(NAS) 실측 응답을 줄인 것 — <b>날짜 필드가 없다.</b> 장중인가는 시계가, 종가일은 일봉이 정한다. */
    private void stubUsStock() {
        stub(US_STOCK_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output":{"rsym":"DNASAAPL","curr":"USD","last":"306.1920","base":"300.0000",
                           "t_xprc":"432282","t_xrat":"+0.20","t_rate":"1411.80"}}
                """);
    }

    /** 나스닥 종합 실측 응답을 줄인 것. 환율과 같은 스키마다. */
    private void stubUsIndex() {
        stub(US_INDEX_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output1":{"prdy_ctrt":"-0.32","hts_kor_isnm":"나스닥 종합",
                            "ovrs_nmix_prpr":"26644.91","stck_shrn_iscd":"COMP"},
                 "output2":[{"stck_bsop_date":"20260817","ovrs_nmix_prpr":"26644.91"}]}
                """);
    }

    @Test
    @DisplayName("국내 종목 시세 한 번이 차트까지 채운다 — 같은 엔드포인트를 두 번 부르지 않는다")
    void aDomesticQuoteSeedsItsChart() {
        // 실물 감사(2026-09-29): /s 삼전의 차트가 글보다 16초 늦게 나갔다 — 시세와 같은 FHKST03010100을
        // 창만 바꿔 한 번 더 불렀고, 호출 사이 1초에 느린 모의 서버가 겹쳤다
        stubStock();
        org.springframework.cache.CacheManager caches =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager(
                        io.saiden.economyhelper.config.CacheNames.STOCK_SERIES);
        KisStockApi seeding = apiWith(List.of(KOSPI), List.of(NASDAQ_KIS), caches);

        seeding.stock("005930");

        assertThat(caches.getCache(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES)
                .get("stock:005930", List.class))
                .as("dailyBars의 @Cacheable 키와 같은 칸이어야 뒤이은 차트 조회가 적중한다")
                .isEqualTo(seeding.dailyBars("005930"));
        server.verify(2, getRequestedFor(urlPathEqualTo(STOCK_PATH)));
    }

    @Test
    @DisplayName("일별 행이 망가져도 시세는 나간다 — 차트를 미리 채우는 것은 보충이다")
    void aBrokenChartRowNeverKillsTheQuote() {
        // astra6 리뷰(2026-09-29): output2 변환이 시세 경로에 있으면 잘못된 날짜 하나가 정상 현재가까지
        // 던지게 한다 — 폴백이 돌고 kisStock 브레이커에 실패가 쌓인다
        stub(STOCK_PATH, """
                {"rt_cd":"0","output1":{"hts_kor_isnm":"삼성전자","stck_prpr":"268500","prdy_ctrt":"-2.19"},
                 "output2":[{"stck_bsop_date":"20260230","stck_clpr":"268500"},
                            {"stck_bsop_date":"20260818","stck_clpr":"숫자아님"}]}
                """);
        org.springframework.cache.CacheManager caches =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager(
                        io.saiden.economyhelper.config.CacheNames.STOCK_SERIES);

        assertThat(apiWith(List.of(KOSPI), List.of(NASDAQ_KIS), caches).stock("005930").price().value())
                .isEqualByComparingTo("268500");
        assertThat(caches.getCache(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES).get("stock:005930"))
                .as("못 읽은 행으로는 채우지 않는다 — 차트 조회가 따로 부른다").isNull();
    }

    @Test
    @DisplayName("마지막 거래일이 오늘이 아니면 종가다 — 쉬는 날 현재가 자리의 값에 지금 시각을 찍지 않는다")
    void marksTheLastSessionCloseAsNotRealtime() {
        // 화요일 17시(KST)인데 마지막 봉이 금요일이다
        stub(STOCK_PATH, """
                {"rt_cd":"0","output1":{"hts_kor_isnm":"삼성전자","stck_prpr":"268500","prdy_ctrt":"-2.19"},
                 "output2":[{"stck_bsop_date":"20260814","stck_clpr":"268500"},
                            {"stck_bsop_date":"20260813","stck_clpr":"270000"}]}
                """);

        StockQuote quote = api.stock("005930");

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.at()).isEqualTo(Instant.parse("2026-08-13T15:00:00Z"));
    }

    @Test
    @DisplayName("오늘 봉이 있으면 실시간이고 읽은 시각을 기준으로 든다")
    void keepsTodaysSessionRealtime() {
        stubStock();

        StockQuote quote = api.stock("005930");

        assertThat(quote.realtime()).isTrue();
        assertThat(quote.at()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("미국 지수는 미국 달력으로 견준다 — 서울 새벽 2시는 뉴욕 장중이다")
    void judgesUsIndexFreshnessOnTheUsCalendar() {
        // KST 2026-08-19 02:00 = 뉴욕 2026-08-18 13:00(장중). 봉 날짜 20260818은 뉴욕의 오늘이다
        KisStockApi atNight = apiAt(Instant.parse("2026-08-18T17:00:00Z"));
        stub(US_INDEX_PATH, """
                {"rt_cd":"0","output1":{"prdy_ctrt":"-0.32","ovrs_nmix_prpr":"26644.91"},
                 "output2":[{"stck_bsop_date":"20260818","ovrs_nmix_prpr":"26644.91"}]}
                """);

        assertThat(atNight.quote(NASDAQ).realtime()).isTrue();
    }

    @Test
    @DisplayName("장이 끝난 미국 지수는 그날의 종가다 — 오전 9시 브리핑에서 나스닥만 「지금」으로 나가 엔비디아의 (종가)와 갈렸다")
    void marksAUsIndexClosingAfterTheSession() {
        // KST 2026-08-19(수) 09:00 = 뉴욕 2026-08-18(화) 20:00. 뉴욕 자정까지는 봉 날짜가 「오늘」이다
        KisStockApi morning = apiAt(Instant.parse("2026-08-19T00:00:00Z"));
        stub(US_INDEX_PATH, """
                {"rt_cd":"0","output1":{"prdy_ctrt":"-0.32","ovrs_nmix_prpr":"26644.91"},
                 "output2":[{"stck_bsop_date":"20260818","ovrs_nmix_prpr":"26644.91"}]}
                """);

        StockQuote quote = morning.quote(NASDAQ);

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 8, 18)));
    }

    // --- 미국 종목의 기준 — price-detail에는 날짜가 없어 뉴욕 정규장 달력으로 가른다 ---

    @Test
    @DisplayName("미국 종목은 주말이면 종가다 — 토요일에 금요일 종가에 지금 시각을 찍지 않는다")
    void marksAUsStockClosingOnTheWeekend() {
        // KST 토요일 20:00 = 뉴욕 토요일 07:00. 종가일은 달력이 아니라 일봉의 마지막 날짜(금요일 2026-08-21)다
        KisStockApi weekend = apiAt(Instant.parse("2026-08-22T11:00:00Z"));
        stubUsStock();
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20260821", "20260820"));

        StockQuote quote = weekend.quote(APPLE);

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.at()).as("지수 경로와 같은 모양 — 그 날짜의 KST 자정")
                .isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 8, 21)));
    }

    @Test
    @DisplayName("평일 휴장일에도 종가일은 일봉이 확인한 거래일이다 — 달력으로 만든 날짜는 없는 거래일이다")
    void neverInventsAClosingDateOnAHoliday() {
        // 2026-09-07 월요일(노동절) 뉴욕 20:00. 달력으로는 「오늘 16시에 끝난 장」이지만 그런 장은 없었다 —
        // dailyprice의 마지막 행은 금요일(09-04)이고 그것이 유일하게 확인된 거래일이다
        KisStockApi holidayEvening = apiAt(Instant.parse("2026-09-08T00:00:00Z"));
        stubUsStock();
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20260904", "20260903"));

        StockQuote quote = holidayEvening.quote(APPLE);

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 9, 4)))
                .isNotEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 9, 7)));
    }

    @Test
    @DisplayName("정규장 밖에 일봉을 못 받으면 종가를 확인하지 못한다 — last(주간거래·시간외일 수 있다)를 내지 않고 던진다")
    void throwsOutsideTheSessionWhenTheSeriesIsUnavailable() {
        // 던지면 부르는 쪽이 다음 출처(FMP)로 넘어가거나 「잠시 후 다시」다 — 틀린 값보다 낫다
        KisStockApi weekend = apiAt(Instant.parse("2026-08-22T11:00:00Z"));
        stubUsStock();
        server.stubFor(get(urlPathEqualTo(US_STOCK_SERIES_PATH)).willReturn(aResponse().withStatus(500)));

        assertThatThrownBy(() -> weekend.quote(APPLE)).isNotInstanceOf(KisStockApi.Unsupported.class);
    }

    @Test
    @DisplayName("정규장 중에 일봉을 못 받으면 last는 정규장 체결이다 — 실시간으로 낸다")
    void staysLiveDuringTheSessionWhenTheSeriesIsUnavailable() {
        Instant midSession = Instant.parse("2026-08-19T17:00:00Z"); // 뉴욕 수요일 13:00(EDT)
        stubUsStock();
        server.stubFor(get(urlPathEqualTo(US_STOCK_SERIES_PATH)).willReturn(aResponse().withStatus(500)));

        StockQuote quote = apiAt(midSession).quote(APPLE);

        assertThat(quote.realtime()).isTrue();
        assertThat(quote.at()).isEqualTo(midSession);
    }

    @Test
    @DisplayName("개장 전에 그날 봉이 이미 와 있어도 종가는 전 거래일이다 — 주간거래가 그날 날짜로 봉을 만든다")
    void ignoresTodaysPreOpenBar() {
        KisStockApi preMarket = apiAt(Instant.parse("2026-12-09T13:00:00Z")); // 뉴욕 12/09 08:00(EST)
        stubUsStock();
        stub(US_STOCK_SERIES_PATH, """
                {"rt_cd":"0","output2":[{"xymd":"20261209","clos":"352.6670"},
                                        {"xymd":"20261208","clos":"354.0500"},
                                        {"xymd":"20261207","clos":"349.4600"}]}""");

        StockQuote quote = preMarket.quote(APPLE);

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.price().value()).isEqualByComparingTo("354.05");
        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 12, 8)));
    }

    @Test
    @DisplayName("종가일을 알려고 받은 일봉은 차트 캐시에 심는다 — 차트가 KIS를 다시 부르지 않는다")
    void seedsTheUsSeriesCacheWhileDecidingTheBasis() {
        org.springframework.cache.CacheManager caches =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES);
        KisStockApi weekend = apiWith(List.of(KOSPI), List.of(NASDAQ_KIS), caches,
                Instant.parse("2026-08-22T11:00:00Z"));
        stubUsStock();
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20260821", "20260820"));

        weekend.quote(APPLE);

        assertThat(caches.getCache(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES).get("us:AAPL")).isNotNull();
        server.verify(1, getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH)));
    }

    @Test
    @DisplayName("뉴욕 정규장 안이면 실시간이다 — 수요일 13:00")
    void keepsAUsStockLiveDuringTheSession() {
        Instant midSession = Instant.parse("2026-08-19T17:00:00Z"); // 뉴욕 수요일 13:00(EDT)
        stubUsStock();
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20260819", "20260818"));

        StockQuote quote = apiAt(midSession).quote(APPLE);

        assertThat(quote.realtime()).isTrue();
        assertThat(quote.at()).isEqualTo(midSession);
    }

    @Test
    @DisplayName("개장 전이면 전 거래일 종가다 — 수요일 08:00의 현재가 자리에는 화요일 종가가 와 있다")
    void marksAUsStockClosingBeforeTheOpen() {
        KisStockApi preMarket = apiAt(Instant.parse("2026-08-19T12:00:00Z")); // 뉴욕 수요일 08:00(EDT)
        stubUsStock();
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20260818", "20260817"));

        StockQuote quote = preMarket.quote(APPLE);

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 8, 18)));
    }

    @Test
    @DisplayName("한국 낮의 미국 주간거래 값은 종가가 아니다 — 마지막 정규장 종가로 답하고 오지 않은 날의 봉은 차트에 넣지 않는다")
    void answersTheRegularCloseWhileKisQuotesTheOvernightSession() {
        // 실측 2026-12-09 11:27 KST(뉴욕 12/08 21:27, 정규장·시간외 다 끝남): price-detail last가 352.3980→352.6670으로
        // 움직였고 dailyprice 맨 위에 아직 오지 않은 뉴욕 날짜 20261209 행이 있었다 — KIS 주간거래 체결이다
        org.springframework.cache.CacheManager caches =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES);
        KisStockApi seoulMorning = apiWith(List.of(KOSPI), List.of(NASDAQ_KIS), caches,
                Instant.parse("2026-12-09T02:27:00Z"));
        stub(US_STOCK_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output":{"rsym":"DNASAAPL","curr":"USD","last":"352.3980","base":"354.0500"}}
                """);
        stub(US_STOCK_SERIES_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output1":{"rsym":"DNASAAPL","zdiv":"4","nrec":"100"},
                 "output2":[{"xymd":"20261209","clos":"352.3980"},
                            {"xymd":"20261208","clos":"354.0500"},
                            {"xymd":"20261207","clos":"349.4600"}]}""");

        StockQuote quote = seoulMorning.quote(APPLE);

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.price().value()).isEqualByComparingTo("354.05");
        assertThat(quote.changePercent().percent()).as("12/08 정규장의 등락 — 349.46 → 354.05")
                .isEqualByComparingTo("1.31");
        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 12, 8)));
        @SuppressWarnings("unchecked")
        List<io.saiden.economyhelper.shared.domain.DailyBar> chart = (List<io.saiden.economyhelper.shared.domain.DailyBar>)
                caches.getCache(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES).get("us:AAPL").get();
        assertThat(chart).extracting(bar -> bar.date().toString()).containsExactly("2026-12-07", "2026-12-08");
    }

    @Test
    @DisplayName("정규장 밖이면 현재가 자리 값을 쓰지 않고 일봉 종가로 답한다 — 시간외 체결이 (종가)로 나가지 않는다")
    void answersTheBarCloseAfterHours() {
        // 뉴욕 12/08 18:00 — 시간외 중. price-detail last(306.1920)가 시간외 체결이어도 종가는 일봉의 306.19다
        KisStockApi afterHours = apiAt(Instant.parse("2026-12-08T23:00:00Z"));
        stubUsStock();
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20261208", "20261207"));

        StockQuote quote = afterHours.quote(APPLE);

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.price().value()).isEqualByComparingTo("306.19");
        assertThat(quote.changePercent().percent()).as("300.00 → 306.19").isEqualByComparingTo("2.06");
        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 12, 8)));
    }

    @Test
    @DisplayName("정규장 시각이어도 오늘 봉이 없으면 장이 안 열린 날이다 — 전 거래일 종가를 실시간이라 하지 않는다")
    void marksAWeekdayHolidayAsClosed() {
        // 2026-12-25(금) 크리스마스 뉴욕 12:00 — 평일 휴장. 일봉 마지막은 12/24
        KisStockApi holidayNoon = apiAt(Instant.parse("2026-12-25T17:00:00Z"));
        stubUsStock();
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20261224", "20261223"));

        StockQuote quote = holidayNoon.quote(APPLE);

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 12, 24)));
    }

    @Test
    @DisplayName("정규장 중 오늘 봉이 차트 캐시에 있으면 일봉을 다시 묻지 않는다 — 시세 캐시가 끝날 때마다 1초를 더 쓰지 않는다")
    void reusesTheCachedSeriesDuringTheSession() {
        org.springframework.cache.CacheManager caches =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES);
        caches.getCache(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES).put("us:AAPL", List.of(
                new io.saiden.economyhelper.shared.domain.DailyBar(LocalDate.of(2026, 8, 18), new java.math.BigDecimal("300")),
                new io.saiden.economyhelper.shared.domain.DailyBar(LocalDate.of(2026, 8, 19), new java.math.BigDecimal("306"))));
        Instant midSession = Instant.parse("2026-08-19T17:00:00Z"); // 뉴욕 수요일 13:00(EDT)
        stubUsStock();

        StockQuote quote = apiWith(List.of(KOSPI), List.of(NASDAQ_KIS), caches, midSession).quote(APPLE);

        assertThat(quote.realtime()).isTrue();
        assertThat(quote.price().value()).isEqualByComparingTo("306.1920");
        server.verify(0, getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH)));
    }

    @Test
    @DisplayName("날짜를 못 읽는 일봉 한 줄은 그 줄만 빠진다 — 차트가 통째로 빠지지 않는다")
    void dropsOnlyTheRowWithAnUnreadableDate() {
        stub(STOCK_PATH, """
                {"rt_cd":"0","output1":{"hts_kor_isnm":"삼성전자","stck_prpr":"268500"},
                 "output2":[{"stck_bsop_date":"","stck_clpr":"1"},
                            {"stck_bsop_date":"20260818","stck_clpr":"268500"},
                            {"stck_bsop_date":"20260814","stck_clpr":"270000"}]}
                """);

        assertThat(api.dailyBars("005930")).extracting(bar -> bar.date().toString())
                .containsExactly("2026-08-14", "2026-08-18");
    }

    @Test
    @DisplayName("국내 지수 시세도 차트를 채운다 — 코스피·코스닥")
    void aDomesticIndexQuoteSeedsItsChart() {
        stubIndex();
        org.springframework.cache.CacheManager caches =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager(
                        io.saiden.economyhelper.config.CacheNames.STOCK_SERIES);
        KisStockApi seeding = apiWith(List.of(KOSPI), List.of(NASDAQ_KIS), caches);

        seeding.index(new Index(KOSPI.name(), null));

        assertThat(caches.getCache(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES)
                .get("index:" + KOSPI.name(), List.class)).isNotEmpty();
    }

    @Test
    @DisplayName("미국 지수 시세 한 번이 차트까지 채운다 — 국내와 같은 규칙이고, 지수 둘이면 브리핑에서 KIS 2초다")
    void aUsIndexQuoteSeedsItsChart() {
        // 지수 일봉(usIndexSeries)은 시세와 같은 FHKST03030100을 창만 넓혀 한 번 더 불렀다 — 국내 종목(2026-09-29)과 같은 자리
        stub(US_INDEX_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output1":{"prdy_ctrt":"-0.32","hts_kor_isnm":"나스닥 종합","ovrs_nmix_prpr":"26644.91"},
                 "output2":[{"stck_bsop_date":"20260817","ovrs_nmix_prpr":"26644.91"},
                            {"stck_bsop_date":"20260814","ovrs_nmix_prpr":"26588.49"}]}
                """);
        org.springframework.cache.CacheManager caches =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager(
                        io.saiden.economyhelper.config.CacheNames.STOCK_SERIES);
        KisStockApi seeding = apiWith(List.of(KOSPI), List.of(NASDAQ_KIS), caches);

        seeding.quote(NASDAQ);

        assertThat(caches.getCache(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES)
                .get("us:^IXIC", List.class))
                .as("dailyBarsOfUs의 @Cacheable 키와 같은 칸이어야 뒤이은 차트 조회가 적중한다")
                .isEqualTo(seeding.dailyBarsOfUs("^IXIC"));
        server.verify(getRequestedFor(urlPathEqualTo(US_INDEX_PATH))
                // 차트 창(25일)으로 묻는다 — 시세 창(7일)이면 열나흘 차트가 안 된다
                .withQueryParam("FID_INPUT_DATE_1", WireMock.equalTo("20260724")));
    }

    @Test
    @DisplayName("미국 지수의 일별 행이 망가져도 시세는 나간다 — 차트를 미리 채우는 것은 보충이다")
    void aBrokenUsIndexRowNeverKillsTheQuote() {
        // astra6 리뷰(2026-10-15): 해외지수 응답의 종가를 숫자로 받으면 output2의 한 행이 시세(output1)까지 던진다 —
        // 국내 경로가 output2를 JsonNode로 받아 늦게 변환하는 것과 같은 자리. 환율도 같은 레코드를 읽는다
        stub(US_INDEX_PATH, """
                {"rt_cd":"0","output1":{"prdy_ctrt":"-0.32","ovrs_nmix_prpr":"26644.91"},
                 "output2":[{"stck_bsop_date":"20260817","ovrs_nmix_prpr":"숫자아님"},
                            {"stck_bsop_date":"20260814","ovrs_nmix_prpr":"26588.49"}]}
                """);
        org.springframework.cache.CacheManager caches =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager(
                        io.saiden.economyhelper.config.CacheNames.STOCK_SERIES);

        assertThat(apiWith(List.of(KOSPI), List.of(NASDAQ_KIS), caches).quote(NASDAQ).price().value())
                .isEqualByComparingTo("26644.91");
        assertThat(caches.getCache(io.saiden.economyhelper.config.CacheNames.STOCK_SERIES).get("us:^IXIC", List.class))
                .as("못 읽은 행만 빠진다 — 날짜를 못 읽는 행과 같은 규칙")
                .extracting(bar -> ((io.saiden.economyhelper.shared.domain.DailyBar) bar).date().toString())
                .containsExactly("2026-08-14");
    }

    @Test
    @DisplayName("미리 채우는 키가 @Cacheable 키와 글자까지 같다 — 어긋나면 조용히 호출이 둘로 돌아간다")
    void seededKeysMatchTheCacheableKeys() throws NoSuchMethodException {
        assertThat(KisStockApi.class.getMethod("dailyBars", String.class)
                .getAnnotation(org.springframework.cache.annotation.Cacheable.class).key())
                .isEqualTo("'stock:' + #code");
        assertThat(KisStockApi.class.getMethod("dailyBarsOfIndex", String.class)
                .getAnnotation(org.springframework.cache.annotation.Cacheable.class).key())
                .isEqualTo("'index:' + #name");
        assertThat(KisStockApi.class.getMethod("dailyBarsOfUs", String.class)
                .getAnnotation(org.springframework.cache.annotation.Cacheable.class).key())
                .isEqualTo("'us:' + #symbol");
    }

    @Test
    @DisplayName("국내 종목은 현재가와 한글명을 응답에서 읽는다 — 전일 종가가 아니다")
    void readsDomesticStock() {
        stubStock();

        StockQuote quote = api.stock("005930");

        assertThat(quote.name()).isEqualTo("삼성전자");
        assertThat(quote.price().value()).isEqualByComparingTo("268500");
        assertThat(quote.changePercent().percent()).isEqualByComparingTo("-2.19");
        assertThat(quote.source()).isEqualTo(StockSource.KIS);
        assertThat(quote.currency()).isEqualTo(StockQuote.Money.KRW);
        assertThat(quote.market()).isEqualTo(StockQuote.Market.DOMESTIC);
        assertThat(quote.realtime())
                .as("이게 이 출처를 1순위에 세운 이유다 — 2순위는 전일 종가뿐이다")
                .isTrue();
    }

    @Test
    @DisplayName("국내 지수 등락률은 필드 이름이 종목과 다르다 — prdy_ctrt로 읽으면 조용히 사라진다")
    void readsTheIndexSpecificChangeField() {
        stubIndex();

        StockQuote quote = api.index(KOSPI);

        assertThat(quote.price().value()).isEqualByComparingTo("6869.83");
        assertThat(quote.changePercent().percent())
                .as("응답에 prdy_ctrt는 아예 없다. 종목 이름으로 읽었다면 여기가 null이다")
                .isEqualByComparingTo("-1.55");
        assertThat(quote.currency())
                .as("지수는 통화 단위가 없다 — 원화 환산 대상이 아니다")
                .isEqualTo(StockQuote.Money.NONE);
    }

    @Test
    @DisplayName("지수 이름은 응답이 아니라 설정 것을 쓴다 — 코스피는 '종합', 코스닥은 'KOSDAQ'이다")
    void discardsTheGenericIndexName() {
        stubIndex();

        assertThat(api.index(KOSPI).name())
                .as("응답의 hts_kor_isnm을 그대로 쓰면 화면에 「종합」·「KOSDAQ」이 찍힌다")
                .isEqualTo("코스피");
    }

    @Test
    @DisplayName("국내 종목·지수는 시장 구분이 다르다 — J는 주식, U는 업종이다")
    void sendsTheRightMarketDivision() {
        stubStock();
        stubIndex();

        api.stock("005930");
        api.index(KOSPI);

        server.verify(getRequestedFor(urlPathEqualTo(STOCK_PATH))
                .withQueryParam("FID_COND_MRKT_DIV_CODE", WireMock.equalTo("J"))
                .withQueryParam("FID_INPUT_ISCD", WireMock.equalTo("005930"))
                // 수정주가로 받는다 — 분할 전 가격이 섞이면 '지금 얼마냐'가 아니게 된다
                .withQueryParam("FID_ORG_ADJ_PRC", WireMock.equalTo("0"))
                // 차트 창(25일)으로 묻는다 — output2가 그대로 차트가 되어 일봉 호출이 따로 안 나간다.
                // 오늘만 물으면 휴일·이른 아침에 빈손이 되는 것도 함께 막는다
                .withQueryParam("FID_INPUT_DATE_1", WireMock.equalTo("20260724"))
                .withQueryParam("FID_INPUT_DATE_2", WireMock.equalTo("20260818")));
        server.verify(getRequestedFor(urlPathEqualTo(INDEX_PATH))
                .withQueryParam("FID_COND_MRKT_DIV_CODE", WireMock.equalTo("U"))
                .withQueryParam("FID_INPUT_ISCD", WireMock.equalTo("0001")));
    }

    @Test
    @DisplayName("미국 지수는 KIS 전용 심볼로 부른다 — ^IXIC를 그대로 주면 모른다")
    void translatesTheUsIndexSymbol() {
        stubUsIndex();

        StockQuote quote = api.quote(NASDAQ);

        assertThat(quote.name()).isEqualTo("나스닥");
        assertThat(quote.price().value()).isEqualByComparingTo("26644.91");
        assertThat(quote.changePercent().percent()).isEqualByComparingTo("-0.32");
        assertThat(quote.market()).isEqualTo(StockQuote.Market.US);
        server.verify(getRequestedFor(urlPathEqualTo(US_INDEX_PATH))
                .withQueryParam("FID_COND_MRKT_DIV_CODE", WireMock.equalTo("N"))
                .withQueryParam("FID_INPUT_ISCD", WireMock.equalTo("COMP")));
    }

    @Test
    @DisplayName("미국 종목 등락률은 last와 base로 낸다 — t_xrat은 원화 환산가 기준이라 틀리다")
    void computesTheDollarChangeItself() {
        // 실측값은 t_xrat과 우연히 같은 자리에 떨어져(둘 다 +0.20) 잘못 읽어도 통과한다.
        // 그래서 base만 벌려 둘이 확실히 갈리게 한다 — 실물 필드 이름은 그대로다
        stub(US_STOCK_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output":{"rsym":"DNASAAPL","curr":"USD","last":"306.1920","base":"300.0000",
                           "t_xprc":"432282","t_xrat":"+0.20","t_rate":"1411.80"}}
                """);

        StockQuote quote = apiAt(US_MID_SESSION).quote(APPLE);

        assertThat(quote.price().value()).isEqualByComparingTo("306.1920");
        assertThat(quote.changePercent().percent())
                .as("t_xrat(+0.20)을 읽었다면 여기서 갈린다")
                .isEqualByComparingTo("2.06");
        assertThat(quote.currency()).isEqualTo(StockQuote.Money.USD);
        assertThat(quote.name())
                .as("응답에 이름이 아예 없다 — rsym뿐이라 표시 이름은 설정에서 온다")
                .isEqualTo("애플");
        server.verify(getRequestedFor(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NAS"))
                .withQueryParam("SYMB", WireMock.equalTo("AAPL")));
    }

    @Test
    @DisplayName("검색이 비워 보낸 조회 키를 설정 표에서 채운다 — 브리핑과 같은 값이 나와야 한다")
    void fillsLookupKeysFromConfiguration() {
        stubIndex();
        stubUsIndex();

        // /stock 코스피 · /stock 나스닥이 오는 모양이다 — LLM은 업종코드도 KIS 심볼도 모른다
        assertThat(api.index(new Index("코스피", null)).name()).isEqualTo("코스피");
        assertThat(api.quote(new UsSymbol("^IXIC", "나스닥 종합")).name())
                .as("이름은 부르는 쪽 것을 쓴다 — 표는 KIS 심볼만 준다")
                .isEqualTo("나스닥 종합");

        server.verify(getRequestedFor(urlPathEqualTo(INDEX_PATH))
                .withQueryParam("FID_INPUT_ISCD", WireMock.equalTo("0001")));
        server.verify(getRequestedFor(urlPathEqualTo(US_INDEX_PATH))
                .withQueryParam("FID_INPUT_ISCD", WireMock.equalTo("COMP")));
    }

    @Test
    @DisplayName("설정에 없는 미국 종목도 조회한다 — 나스닥에 없으면 뉴욕으로 다시 묻는다")
    void findsTheExchangeItself() {
        // 실측(2026-08-19): 거래소가 빗나가면 에러가 아니라 rt_cd=0에 41개 필드 값이
        // 전부 빈 문자열로 온다. 없는 티커도 똑같다 — 그래서 "비었으면 다음 거래소"가 성립한다
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NAS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                                 "output":{"rsym":"","zdiv":"","curr":"","last":"","base":"",
                                           "t_xrat":"","t_rate":"","tvol":"","tamt":""}}""")));
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NYS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                                 "output":{"rsym":"DNYSPATH","curr":"USD",
                                           "last":"15.5800","base":"15.9900","t_xrat":"-2.56"}}""")));

        StockQuote quote = apiAt(US_MID_SESSION).quote(new UsSymbol("PATH", "유아이패스"));

        assertThat(quote.name()).isEqualTo("유아이패스");
        assertThat(quote.price().value()).isEqualByComparingTo("15.5800");
        assertThat(quote.source()).isEqualTo(StockSource.KIS);
        assertThat(exchanges.remembered)
                .as("한 번 찾았으면 기억한다 — 거래소는 바뀌지 않는다")
                .containsEntry("PATH", "NYS");
    }

    @Test
    @DisplayName("클래스 주식은 KIS 표기 BRK/B로 묻는다 — BRK.B·BRK-B로 물으면 어느 거래소에도 없다")
    void asksClassSharesInKisNotation() {
        // KIS 해외 마스터(nysmst.cod, 2026-10-03)가 BRK/A·BRK/B·ABR/D처럼 「/」로 적는다
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                                 "output":{"rsym":"","curr":"","last":"","base":"","t_xrat":""}}""")));
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NYS"))
                .withQueryParam("SYMB", WireMock.equalTo("BRK/B"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                                 "output":{"rsym":"DNYSBRK/B","curr":"USD",
                                           "last":"480.1200","base":"478.0000","t_xrat":"0.44"}}""")));

        assertThat(apiAt(US_MID_SESSION).quote(new UsSymbol("BRK.B", "BRK.B")).price().value()).isEqualByComparingTo("480.1200");
        assertThat(apiAt(US_MID_SESSION).quote(new UsSymbol("BRK-B", "BRK-B")).price().value()).isEqualByComparingTo("480.1200");
    }

    @Test
    @DisplayName("나스닥이 초당 한도에 걸려도 뉴욕은 시도한다 — 초당 1건이라 그게 흔한 경로다")
    void triesTheNextExchangeEvenWhenTheFirstIsThrottled() {
        // rt_cd=1은 request()가 던진다 — 그 예외가 루프를 빠져나가면 NYS를 시도조차 못 한다.
        // 이 앱키는 초당 1건이라 탐색 두 번째 호출이 실제로 여기 걸린다
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NAS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"1","msg_cd":"EGW00201",
                                 "msg1":"초당 거래건수를 초과하였습니다."}""")));
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NYS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"0","output":{"rsym":"DNYSPATH","curr":"USD",
                                 "last":"15.5800","base":"15.9900"}}""")));

        StockQuote quote = apiAt(US_MID_SESSION).quote(new UsSymbol("PATH", "유아이패스"));

        assertThat(quote.price().value()).isEqualByComparingTo("15.5800");
        assertThat(exchanges.remembered).containsEntry("PATH", "NYS");
    }

    @Test
    @DisplayName("거래소를 다 물어도 못 찾으면 던진다 — 빈 값을 돌려주면 2순위가 안 뜬다")
    void throwsWhenEveryExchangeFails() {
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"1","msg_cd":"EGW00201",
                                 "msg1":"초당 거래건수를 초과하였습니다."}""")));

        assertThatThrownBy(() -> api.quote(new UsSymbol("PATH", "유아이패스")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("나스닥·뉴욕이 비면 아멕스까지 본다 — Arca 상장 ETF가 거기 있다")
    void findsArcaEtfsOnAmex() {
        // 실측(2026-08-26, 모의계정 12/12 rt_cd=0): SCHD·JEPI·SOXL이 NAS·NYS에서는 값이
        // 전부 빈 문자열이고 AMS에서만 온다(rsym=DAMSSCHD, etyp_nm=ETF).
        // 2순위 FMP는 무료 티어가 402로 막으므로 AMS를 빼면 그것들이 통째로 빈손이다
        for (String empty : new String[] {"NAS", "NYS"}) {
            server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                    .withQueryParam("EXCD", WireMock.equalTo(empty))
                    .willReturn(aResponse().withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("""
                                    {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                                     "output":{"rsym":"","zdiv":"","curr":"","last":"","base":""}}""")));
        }
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("AMS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                                 "output":{"rsym":"DAMSSCHD","curr":"USD","etyp_nm":"ETF",
                                           "last":"35.1100","base":"35.2100"}}""")));

        StockQuote quote = apiAt(US_MID_SESSION).quote(new UsSymbol("SCHD", "SCHD"));

        assertThat(quote.price().value()).isEqualByComparingTo("35.1100");
        assertThat(quote.currency()).isEqualTo(StockQuote.Money.USD);
        assertThat(exchanges.remembered)
                .as("아멕스도 기억한다 — 그래야 반복 검색이 탐색 비용을 다시 안 낸다")
                .containsEntry("SCHD", "AMS");
    }

    @Test
    @DisplayName("국내 종목코드를 KIS가 모르면 Unsupported다 — 미국 티커가 이 길로 들어온다")
    void treatsAnUnknownDomesticCodeAsUnsupported() {
        // ⚠️ LLM이 market을 빼면 isUs()가 거짓이라 **미국 티커가 국내 경로로** 들어와 여기서 터진다. 평범한 IllegalStateException이면
        //    kisStock 브레이커가 상대 장애로 세어 열 번에 열리고, 그러면 KIS 전체가 60초 죽는다
        stub(STOCK_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output":{"stck_prpr":"","prdy_ctrt":"","hts_avls":""}}""");

        assertThatThrownBy(() -> api.stock("JEPI"))
                .isInstanceOf(KisStockApi.Unsupported.class)
                .as("KIS가 모르는 것은 장애가 아니다 — StockService가 「못 찾음」으로 답한다")
                .isInstanceOf(StockClient.NotFound.class);
    }

    @Test
    @DisplayName("세 거래소가 다 비면 Unsupported다 — 이 실패가 브레이커에 쌓이면 안 된다")
    void treatsAnUnknownSymbolAsUnsupported() {
        // ⚠️ IllegalStateException이면 없는 심볼을 몇 번 검색하는 것으로 kisStock 브레이커가
        //    열려 국내 시세가 전일 종가로 강등되고 미국 시세는 통째로 빈손이 된다
        stub(US_STOCK_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output":{"rsym":"","curr":"","last":"","base":""}}""");

        assertThatThrownBy(() -> api.quote(new UsSymbol("ZZZZ", "없는것")))
                .isInstanceOf(KisStockApi.Unsupported.class);
    }

    @Test
    @DisplayName("값이 없는 거래소에는 종가일을 묻지 않는다 — 없는 티커 하나가 장 밖에서 KIS를 붙들었다")
    void neverAsksTheBasisOfAnEmptyExchange() {
        // 장 밖(토요일)에는 값이 있는 거래소의 일봉으로 종가일을 정한다. 값이 비어 온 거래소는 「여기 없다」일 뿐인데
        // 그 거래소에서도 일봉을 물으면 거래소 셋 × 일봉 셋 = 아홉 번을 간격 문(1초)에서 더 기다린다 —
        // 그 사이 브리핑·다른 /stock이 Congested 폴백으로 밀린다
        KisStockApi weekend = apiAt(Instant.parse("2026-08-22T11:00:00Z"));
        stub(US_STOCK_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.",
                 "output":{"rsym":"","curr":"","last":"","base":""}}""");

        assertThatThrownBy(() -> weekend.quote(new UsSymbol("ZZZZ", "없는것")))
                .isInstanceOf(KisStockApi.Unsupported.class);

        server.verify(3, getRequestedFor(urlPathEqualTo(US_STOCK_PATH)));
        server.verify(0, getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH)));
    }

    @Test
    @DisplayName("종가일은 값이 온 거래소에만 묻는다 — 아멕스 종목의 일봉을 나스닥부터 다시 훑지 않는다")
    void asksTheBasisOnlyOfTheExchangeThatAnswered() {
        KisStockApi weekend = apiAt(Instant.parse("2026-08-22T11:00:00Z"));
        for (String empty : new String[] {"NAS", "NYS"}) {
            server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                    .withQueryParam("EXCD", WireMock.equalTo(empty))
                    .willReturn(aResponse().withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("""
                                    {"rt_cd":"0","output":{"rsym":"","curr":"","last":"","base":""}}""")));
        }
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("AMS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"0","output":{"rsym":"DAMSSCHD","curr":"USD",
                                 "last":"35.1100","base":"35.2100"}}""")));
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20260821", "20260820"));

        StockQuote quote = weekend.quote(new UsSymbol("SCHD", "SCHD"));

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 8, 21)));
        server.verify(1, getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH)));
        server.verify(getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("AMS")));
    }

    @Test
    @DisplayName("값이 온 거래소의 일봉이 비어 있으면 종가를 확인하지 못한다 — KIS가 아는 종목이라 「못 찾음」이 아니다")
    void throwsWhenTheAnsweringExchangeHasNoBars() {
        KisStockApi weekend = apiAt(Instant.parse("2026-08-22T11:00:00Z"));
        stubUsStock();
        stub(US_STOCK_SERIES_PATH, """
                {"rt_cd":"0","msg_cd":"MCA00000","msg1":"정상처리 되었습니다.","output2":[]}""");

        // NotFound로 던지면 2순위 FMP가 402(요금제 밖)일 때 실제 종목이 「찾지 못했습니다」로 나간다
        assertThatThrownBy(() -> weekend.quote(APPLE)).isNotInstanceOf(StockClient.NotFound.class);
        server.verify(1, getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH)));
    }

    @Test
    @DisplayName("기억해 둔 거래소가 있으면 한 번만 부른다 — 탐색은 초당 한도를 두 배로 쓴다")
    void asksOnceWhenTheExchangeIsAlreadyKnown() {
        exchanges.remember("PATH", "NYS");
        stub(US_STOCK_PATH, """
                {"rt_cd":"0","output":{"rsym":"DNYSPATH","curr":"USD",
                 "last":"15.5800","base":"15.9900"}}""");

        // 일봉은 오늘 장이 열렸는지·종가를 확인하려고 값이 온 거래소에 따로 한 번 받는다(아래 종가 테스트들이 본다) —
        // 여기서 세는 것은 시세 탐색뿐이다
        apiAt(Instant.parse("2026-08-19T17:00:00Z")).quote(new UsSymbol("PATH", "유아이패스"));

        server.verify(1, getRequestedFor(urlPathEqualTo(US_STOCK_PATH)));
        server.verify(getRequestedFor(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NYS")));
    }

    @Test
    @DisplayName("장 밖이고 거래소를 알면 일봉만 묻는다 — 쓰지 않을 현재가에 1초를 쓰지 않는다")
    void asksOnlyTheBarsAfterHoursWhenTheExchangeIsKnown() {
        exchanges.remember("AAPL", "NAS");
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20260821", "20260820"));

        StockQuote quote = apiAt(Instant.parse("2026-08-22T11:00:00Z")).quote(APPLE);

        assertThat(quote.realtime()).isFalse();
        assertThat(quote.name()).isEqualTo("애플");
        assertThat(quote.price().value()).isEqualByComparingTo("306.19");
        assertThat(quote.changePercent().percent()).isEqualByComparingTo("2.06");
        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 8, 21)));
        server.verify(0, getRequestedFor(urlPathEqualTo(US_STOCK_PATH)));
        server.verify(1, getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH)));
    }

    @Test
    @DisplayName("기억한 거래소의 일봉이 묵었으면 현재가부터 다시 찾는다 — 상장을 옮긴 종목의 옛 종가를 내지 않는다")
    void searchesAgainWhenTheRememberedExchangeHasOnlyOldBars() {
        exchanges.remember("AAPL", "NYS");
        for (String exchange : new String[] {"NYS", "NAS"}) {
            boolean moved = exchange.equals("NYS");
            server.stubFor(get(urlPathEqualTo(US_STOCK_SERIES_PATH)).withQueryParam("EXCD", WireMock.equalTo(exchange))
                    .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                            .withBody(moved ? usSeriesBody("20260820", "20260819") : usSeriesBody("20260821", "20260820"))));
            server.stubFor(get(urlPathEqualTo(US_STOCK_PATH)).withQueryParam("EXCD", WireMock.equalTo(exchange))
                    .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                            .withBody("{\"rt_cd\":\"0\",\"output\":{\"last\":\"%s\",\"base\":\"%s\"}}"
                                    .formatted(moved ? "" : "306.19", moved ? "" : "300.00"))));
        }

        StockQuote quote = apiAt(Instant.parse("2026-08-22T11:00:00Z")).quote(APPLE);

        assertThat(quote.at()).isEqualTo(KisHeaders.startOfDay(LocalDate.of(2026, 8, 21)));
        assertThat(exchanges.remembered).containsEntry("AAPL", "NAS");
    }

    @Test
    @DisplayName("우리 간격 문이 막혔으면 다음 거래소를 묻지 않는다 — 대기 한도(20초)를 세 번 채운 뒤에야 FMP로 갔다")
    void stopsAtOnceWhenOurOwnGateIsCongested() {
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        KisThrottle jammed = new KisThrottle(TestProperties.builder()
                .kisPacing(java.time.Duration.ZERO, java.time.Duration.ZERO).build()) {
            @Override
            public void pace() {
                asked.incrementAndGet();
                throw new KisThrottle.Congested("밀렸다");
            }
        };
        KisStockApi congested = new KisStockApi(KisFixtures.call(server.baseUrl(), tokens, jammed),
                Clock.fixed(US_MID_SESSION, ZoneOffset.UTC), TestProperties.builder()
                        .indices(List.of(KOSPI)).kisUsIndices(List.of(NASDAQ_KIS)).build(), exchanges, null);

        assertThatThrownBy(() -> congested.quote(APPLE)).isInstanceOf(KisThrottle.Congested.class);
        assertThat(asked).hasValue(1);
    }

    @Test
    @DisplayName("기억한 거래소가 빈손이면 나머지를 다시 훑고 새로 기억한다 — 상장을 옮긴 종목이 30일 빈손이면 안 된다")
    void searchesAgainWhenTheRememberedExchangeIsEmpty() {
        exchanges.remember("PATH", "NAS");
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NAS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"0","output":{"rsym":"","last":"","base":""}}""")));
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NYS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"rt_cd":"0","output":{"rsym":"DNYSPATH",
                                 "last":"15.5800","base":"15.9900"}}""")));

        StockQuote quote = apiAt(US_MID_SESSION).quote(new UsSymbol("PATH", "유아이패스"));

        assertThat(quote.price().value()).isEqualByComparingTo("15.5800");
        assertThat(exchanges.remembered).containsEntry("PATH", "NYS");
    }

    @Test
    @DisplayName("소문자 클래스 주식도 KIS 표기로 바꾼다 — LLM이 brk.b로 넘기면 어느 거래소에도 없다")
    void convertsALowercaseClassShare() {
        assertThat(KisStockApi.kisSymbol("brk.b")).isEqualTo("BRK/B");
        assertThat(KisStockApi.kisSymbol("BF-B")).isEqualTo("BF/B");
        assertThat(KisStockApi.kisSymbol("AAPL")).as("나머지는 그대로").isEqualTo("AAPL");
    }

    @Test
    @DisplayName("현재가가 0이면 던진다 — 지수 심볼이 틀리면 에러가 아니라 0.00이 온다")
    void rejectsZeroAsAPrice() {
        // 실측: FID_INPUT_ISCD=DJI·DJIA가 rt_cd=0에 ovrs_nmix_prpr=0.00으로 왔다.
        // null만 보면 화면에 지수 0이 찍히고 폴백도 일어나지 않는다
        stub(US_INDEX_PATH, """
                {"rt_cd":"0","output1":{"ovrs_nmix_prpr":"0.00","prdy_ctrt":"0.00"}}""");

        assertThatThrownBy(() -> api.quote(NASDAQ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("값이 없습니다");
    }

    @Test
    @DisplayName("이름 없는 지수는 Unsupported다 — 불변 맵의 null 키 NPE가 브레이커에 「상대 장애」로 쌓이면 안 된다")
    void treatsAnIndexWithoutANameAsUnsupported() {
        assertThatThrownBy(() -> api.index(new Index(null, null)))
                .isInstanceOf(KisStockApi.Unsupported.class);
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @Test
    @DisplayName("지수는 표에 없으면 부르지도 않고 던진다 — ^IXIC→COMP 같은 규칙이 없어 만들 요청이 없다")
    void neverGuessesAnIndexSymbol() {
        KisStockApi bare = apiWith(List.of(), List.of());

        // 국내 지수: KIS에는 지수명 검색이 아예 없다
        assertThatThrownBy(() -> bare.index(new Index("코스피 200", null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("업종코드");
        // 미국 지수: ^DJI를 그대로 물으면 KIS는 모른다
        assertThatThrownBy(() -> bare.quote(new UsSymbol("^DJI", "다우")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("미국 지수");

        assertThat(server.getAllServeEvents())
                .as("던지는 것이 곧 2순위로 넘기는 것이다 — 그 전에 호출까지 태울 이유가 없다")
                .isEmpty();
    }

    @Test
    @DisplayName("200에 실려 온 에러를 잡는다 — 초당 한도 초과가 실제로 이 모양으로 온다")
    void detectsErrorsCarriedInsideA200() {
        stub(STOCK_PATH, """
                {"rt_cd":"1","msg_cd":"EGW00201","msg1":"초당 거래건수를 초과하였습니다."}
                """);

        assertThatThrownBy(() -> api.stock("005930"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("초당 거래건수")
                .hasMessageContaining("rt_cd=1");
    }

    @Test
    @DisplayName("500 본문에 실려 온 이유를 꺼낸다 — 무효 토큰이 상대 서버 장애로 읽혔다")
    void readsTheReasonOutOfAnHttpError() {
        // 실측 본문이다(2026-08-19). KIS는 무효 토큰에 401이 아니라 500을 주고 이유는 본문에만
        // 있다. 본문을 버리면 "InternalServerError"만 남아 상대 서버 장애로 오진된다
        server.stubFor(get(urlPathEqualTo(STOCK_PATH)).willReturn(aResponse().withStatus(500)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"rt_cd":"1","msg1":"유효하지 않은 token 입니다.","msg_cd":"EGW00121"}
                        """)));

        assertThatThrownBy(() -> api.stock("005930"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("유효하지 않은 token")
                .hasMessageContaining("EGW00121")
                // 앞당겨 발급해도 낫지 않는다는 사실이 함께 있어야 한다. 없으면 다음 사람이
                // 앱을 다시 띄우며 발급을 연타하고, 그것이 이 상태를 만든 원인이다
                .hasMessageContaining("6시간");
    }

    @Test
    @DisplayName("무효 토큰을 알아차리면 버린다 — 안 버리면 기록된 만료까지 모든 KIS 호출이 죽는다")
    void throwsAwayATokenThatKisRejected() {
        // 500을 이유만 적고 넘어가면 죽은 토큰이 최대 24시간 남아 그 창 동안 모든 KIS 호출이 같은 이유로 실패한다.
        // 미국 종목은 2순위(FMP)가 PATH·ORCL·SNOW를 402로 막아 KIS가 유일한 길이다
        server.stubFor(get(urlPathEqualTo(STOCK_PATH)).willReturn(aResponse().withStatus(500)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"rt_cd":"1","msg1":"유효하지 않은 token 입니다.","msg_cd":"EGW00121"}
                        """)));

        assertThatThrownBy(() -> api.stock("005930")).isInstanceOf(IllegalStateException.class);

        assertThat(tokens.invalidated()).as("버려야 다음 호출이 새 토큰을 받아 스스로 낫는다").isTrue();
    }

    @Test
    @DisplayName("잘못된 앱시크릿(EGW00304)에는 토큰을 버리지 않는다 — 그건 사람이 키를 고쳐야 한다")
    void keepsTheTokenWhenTheSecretIsWrong() {
        // 실측(2026-08-20): 앱시크릿이 틀리면 KIS도 500을 준다. 즉 500은 영구 실패의 기본
        // 표현이다. 이걸 토큰 문제로 읽어 버리면 멀쩡한 토큰을 잃고 알림톡만 한 통 더 가고
        // 결과는 같다 — 우리가 스스로 고칠 수 있는 하나(EGW00121)만 갈라내야 한다
        server.stubFor(get(urlPathEqualTo(STOCK_PATH)).willReturn(aResponse().withStatus(500)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"rt_cd":"1","msg1":"고객식별키가 유효하지 않습니다.","msg_cd":"EGW00304"}
                        """)));

        assertThatThrownBy(() -> api.stock("005930")).isInstanceOf(IllegalStateException.class);

        assertThat(tokens.invalidated()).isFalse();
    }

    @Test
    @DisplayName("거래소가 전부 예외로 실패하면 '현재가가 없다'고 하지 않는다 — 확인한 적 없는 결론이다")
    void neverClaimsAbsenceItDidNotEstablish() {
        // 빈손의 원인이 둘인데 문장이 하나였다: 값이 정말 없는 것과, 물어보지도 못한 것.
        // 후자에 "응답에 현재가가 없습니다"가 나가면 종목이 상장 폐지된 것처럼 읽힌다
        server.stubFor(get(urlPathEqualTo(US_STOCK_PATH)).willReturn(aResponse().withStatus(500)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"rt_cd":"1","msg1":"유효하지 않은 token 입니다.","msg_cd":"EGW00121"}
                        """)));

        assertThatThrownBy(() -> api.quote(new UsSymbol("ORCL", "오라클")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("유효하지 않은 token")
                .hasMessageNotContaining("현재가가 없습니다");
    }

    @Test
    @DisplayName("없는 종목코드는 rt_cd가 0인 채 값만 비어 온다 — 그것도 던져야 폴백한다")
    void throwsWhenThePriceIsMissing() {
        stub(STOCK_PATH, "{\"rt_cd\":\"0\",\"output1\":{}}");

        assertThatThrownBy(() -> api.stock("999999"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("값이 없습니다");
    }

    @Test
    @DisplayName("예외 메시지에 접근토큰이 새지 않는다 — 헤더에 실려 있다")
    void neverLeaksTheToken() {
        server.stubFor(get(urlPathEqualTo(STOCK_PATH)).willReturn(aResponse().withStatus(500)));

        assertThatThrownBy(() -> api.stock("005930"))
                .hasMessageNotContaining(KisFixtures.TOKEN)
                .hasMessageNotContaining("Bearer");
    }

    // --- 일봉(차트) ---

    @Test
    @DisplayName("국내 종목 일봉은 output2에서 읽는다 — 시세는 output1이다")
    void readsDomesticStockSeries() {
        stub(STOCK_PATH, """
                {"rt_cd":"0","output1":{"stck_prpr":"268500"},
                 "output2":[{"stck_bsop_date":"20260818","stck_clpr":"268500"},
                            {"stck_bsop_date":"20260817","stck_clpr":"274500"},
                            {"stck_bsop_date":"20260814","stck_clpr":"271000"}]}""");

        assertThat(api.dailyBars("005930"))
                .as("응답은 최신순인데 그림은 왼쪽이 과거다 — DailySeries가 뒤집는다")
                .extracting(bar -> bar.date().toString())
                .containsExactly("2026-08-14", "2026-08-17", "2026-08-18");
    }

    @Test
    @DisplayName("국내 지수 일봉은 bstp_nmix_prpr다 — 종목 필드로 읽으면 통째로 빈다")
    void readsDomesticIndexSeries() {
        stubIndex();

        assertThat(api.dailyBarsOfIndex("코스피"))
                .singleElement()
                .satisfies(bar -> assertThat(bar.close()).isEqualByComparingTo("6869.83"));
        server.verify(getRequestedFor(urlPathEqualTo(INDEX_PATH))
                .withQueryParam("FID_COND_MRKT_DIV_CODE", WireMock.equalTo("U"))
                .withQueryParam("FID_INPUT_ISCD", WireMock.equalTo("0001"))
                .withQueryParam("FID_PERIOD_DIV_CODE", WireMock.equalTo("D")));
    }

    @Test
    @DisplayName("미국 지수 일봉은 ^IXIC가 아니라 COMP로 묻는다 — 시세와 같은 표를 쓴다")
    void readsUsIndexSeries() {
        stubUsIndex();

        assertThat(api.dailyBarsOfUs("^IXIC"))
                .singleElement()
                .satisfies(bar -> assertThat(bar.close()).isEqualByComparingTo("26644.91"));
        server.verify(getRequestedFor(urlPathEqualTo(US_INDEX_PATH))
                .withQueryParam("FID_COND_MRKT_DIV_CODE", WireMock.equalTo("N"))
                .withQueryParam("FID_INPUT_ISCD", WireMock.equalTo("COMP")));
    }

    @Test
    @DisplayName("차트를 따로 받아도 주간거래 봉은 빠진다 — 시세 캐시만 남고 차트 캐시가 먼저 끝난 경우")
    void dropsTheOvernightBarFromAChartFetchedOnItsOwn() {
        KisStockApi seoulMorning = apiAt(Instant.parse("2026-12-09T02:27:00Z")); // 뉴욕 12/08 21:27
        exchanges.remember("AAPL", "NAS");
        stub(US_STOCK_SERIES_PATH, """
                {"rt_cd":"0","output2":[{"xymd":"20261209","clos":"352.3980"},
                                        {"xymd":"20261208","clos":"354.0500"}]}""");

        assertThat(seoulMorning.dailyBarsOfUs("AAPL")).extracting(bar -> bar.date().toString())
                .containsExactly("2026-12-08");
    }

    @Test
    @DisplayName("주간거래 봉을 빼도 차트는 열나흘이다 — 열넷으로 자른 뒤에 빼면 열사흘이 된다")
    void keepsFourteenBarsAfterDroppingTheOvernightBar() {
        KisStockApi seoulMorning = apiAt(Instant.parse("2026-12-09T02:27:00Z")); // 뉴욕 12/08 21:27
        exchanges.remember("AAPL", "NAS");
        String rows = java.util.stream.IntStream.rangeClosed(1, 20)
                .mapToObj(back -> "{\"xymd\":\"%s\",\"clos\":\"300.0000\"}".formatted(LocalDate.of(2026, 12, 10)
                        .minusDays(back).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)))
                .collect(java.util.stream.Collectors.joining(","));
        stub(US_STOCK_SERIES_PATH, "{\"rt_cd\":\"0\",\"output2\":[" + rows + "]}");

        assertThat(seoulMorning.dailyBarsOfUs("AAPL")).hasSize(14)
                .last().extracting(bar -> bar.date().toString()).isEqualTo("2026-12-08");
    }

    @Test
    @DisplayName("정규장 안이면 오늘 진행 중인 봉은 차트 오른쪽 끝에 둔다 — 그것이 「지금」이다")
    void keepsTodaysBarDuringTheSession() {
        KisStockApi midSession = apiAt(Instant.parse("2026-12-08T17:00:00Z")); // 뉴욕 12/08 12:00
        exchanges.remember("AAPL", "NAS");
        stub(US_STOCK_SERIES_PATH, usSeriesBody("20261208", "20261207"));

        assertThat(midSession.dailyBarsOfUs("AAPL")).extracting(bar -> bar.date().toString())
                .containsExactly("2026-12-07", "2026-12-08");
    }

    @Test
    @DisplayName("미국 종목은 종목 전용 경로로 간다 — 지수 경로는 아는 종목이 일부뿐이었다")
    void readsUsStockSeriesThroughTheStockPath() {
        // ⚠️ 지수 경로에 종목 심볼을 넣으면 AAPL·NVDA·ORCL은 200이지만 PATH는 rt_cd=0에
        //    output2가 빈 배열이다(실측 2026-08-21) — 주가는 나오는데 차트만 조용히 빠진다.
        //    아래 본문은 그날 dailyprice가 실제로 준 것을 줄인 것이다(clos는 소수 넷째까지 온다)
        exchanges.remember("PATH", "NYS");
        stub(US_STOCK_SERIES_PATH, US_STOCK_SERIES_BODY);

        assertThat(apiAt(AFTER_US_SERIES).dailyBarsOfUs("PATH"))
                .extracting(bar -> bar.close().toPlainString())
                .containsExactly("15.7800", "15.9200");

        server.verify(getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH))
                .withQueryParam("SYMB", WireMock.equalTo("PATH"))
                .withQueryParam("EXCD", WireMock.equalTo("NYS"))
                .withQueryParam("GUBN", WireMock.equalTo("0"))
                // ⚠️ MODP=1은 최근 행까지 조정 단위로 스케일해 값이 주가와 어긋난다
                //    (실측 AAPL: MODP=1이 311.94인데 price-detail은 312.06)
                .withQueryParam("MODP", WireMock.equalTo("0")));
        // 지수 경로는 부르지 않는다 — 둘을 함께 부르면 초당 한도를 헛되이 태운다
        server.verify(0, getRequestedFor(urlPathEqualTo(US_INDEX_PATH)));
    }

    @Test
    @DisplayName("기억해 둔 거래소가 있으면 탐색하지 않는다 — 그 한 번이 곧 1초다")
    void reusesTheRememberedExchangeForSeries() {
        exchanges.remember("PATH", "NYS");
        stub(US_STOCK_SERIES_PATH, US_STOCK_SERIES_BODY);

        apiAt(AFTER_US_SERIES).dailyBarsOfUs("PATH");

        server.verify(1, getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH)));
        server.verify(0, getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NAS")));
    }

    @Test
    @DisplayName("거래소를 모르면 훑고, 찾으면 기억한다 — 시세와 같은 순서·같은 목록이다")
    void discoversAndRemembersTheExchangeForSeries() {
        // 나스닥에 없는 종목은 에러가 아니라 빈 output2로 온다 — 시세가 빈 문자열을 주는 것과 같다
        server.stubFor(get(urlPathEqualTo(US_STOCK_SERIES_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NAS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(EMPTY_SERIES_BODY)));
        server.stubFor(get(urlPathEqualTo(US_STOCK_SERIES_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NYS"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(US_STOCK_SERIES_BODY)));

        assertThat(apiAt(AFTER_US_SERIES).dailyBarsOfUs("PATH")).hasSize(2);

        assertThat(exchanges.of("PATH"))
                .as("기억하지 않으면 다음 조회마다 탐색이 되살아난다")
                .isEqualTo("NYS");
        server.verify(getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH))
                .withQueryParam("EXCD", WireMock.equalTo("NAS")));
    }

    @Test
    @DisplayName("어느 거래소에도 칸이 없으면 던진다 — 부르는 쪽이 사진만 뺀다")
    void throwsWhenNoExchangeHasSeries() {
        stub(US_STOCK_SERIES_PATH, EMPTY_SERIES_BODY);

        assertThatThrownBy(() -> api.dailyBarsOfUs("PATH"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PATH");
    }

    @Test
    @DisplayName("미국 지수는 옛 경로 그대로다 — 지수에는 거래소가 없다")
    void keepsIndexSeriesOnTheIndexPath() {
        stub(US_INDEX_PATH, """
                {"rt_cd":"0","msg1":"정상처리 되었습니다.",
                 "output2":[{"stck_bsop_date":"20260820","ovrs_nmix_prpr":"26644.91"},
                            {"stck_bsop_date":"20260819","ovrs_nmix_prpr":"26588.49"}]}""");

        assertThat(api.dailyBarsOfUs("^IXIC"))
                .extracting(bar -> bar.close().toPlainString())
                .containsExactly("26588.49", "26644.91");

        server.verify(getRequestedFor(urlPathEqualTo(US_INDEX_PATH))
                .withQueryParam("FID_INPUT_ISCD", WireMock.equalTo("COMP")));
        server.verify(0, getRequestedFor(urlPathEqualTo(US_STOCK_SERIES_PATH)));
    }

    @Test
    @DisplayName("차트는 창이 더 넓다 — 거래일 열나흘을 담으려면 주말 넷을 넘겨야 한다")
    void widensTheWindowForSeries() {
        stubStock();

        api.dailyBars("005930");

        server.verify(getRequestedFor(urlPathEqualTo(STOCK_PATH))
                // 시세 경로는 이레(20260811)인데 차트는 스무닷새다
                .withQueryParam("FID_INPUT_DATE_1", WireMock.equalTo("20260724"))
                .withQueryParam("FID_INPUT_DATE_2", WireMock.equalTo("20260818")));
    }

    @Test
    @DisplayName("0.00은 값이 아니라 절벽이다 — 없는 코드에 에러가 아니라 0이 온다")
    void dropsZeroBars() {
        stub(STOCK_PATH, """
                {"rt_cd":"0","output1":{"stck_prpr":"268500"},
                 "output2":[{"stck_bsop_date":"20260818","stck_clpr":"268500"},
                            {"stck_bsop_date":"20260817","stck_clpr":"0.00"}]}""");

        assertThat(api.dailyBars("005930"))
                .as("그대로 그리면 차트가 0으로 떨어지는 절벽을 그린다")
                .singleElement()
                .satisfies(bar -> assertThat(bar.close()).isEqualByComparingTo("268500"));
    }

    @Test
    @DisplayName("표에 없는 미국 지수는 부르지도 않는다 — 만들 수 있는 요청이 아니다")
    void refusesAnUnknownUsIndexSeries() {
        assertThatThrownBy(() -> api.dailyBarsOfUs("^DJI"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("^DJI");

        server.verify(0, getRequestedFor(urlPathEqualTo(US_INDEX_PATH)));
    }

    @Test
    @DisplayName("업종코드 없는 지수는 부르지도 않는다 — KIS에는 지수명 검색이 없다")
    void refusesAnIndexSeriesWithoutACode() {
        assertThatThrownBy(() -> api.dailyBarsOfIndex("없는지수"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("업종코드");

        server.verify(0, getRequestedFor(urlPathEqualTo(INDEX_PATH)));
    }

    @Test
    @DisplayName("일봉이 아예 없으면 빈 목록 — 던지지 않는다. 값은 이미 시세가 냈다")
    void returnsEmptyWhenThereAreNoBars() {
        stub(STOCK_PATH, "{\"rt_cd\":\"0\",\"output1\":{\"stck_prpr\":\"268500\"}}");

        assertThat(api.dailyBars("005930"))
                .as("차트는 보충이지 폴백이 아니다 — 그 그림만 빠진다")
                .isEmpty();
    }
}
