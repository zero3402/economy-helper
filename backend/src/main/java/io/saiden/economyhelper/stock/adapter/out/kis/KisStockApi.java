package io.saiden.economyhelper.stock.adapter.out.kis;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.saiden.economyhelper.config.CacheNames;
import io.saiden.economyhelper.config.EconomyHelperProperties.Digest;
import io.saiden.economyhelper.config.EconomyHelperProperties.Index;
import io.saiden.economyhelper.config.EconomyHelperProperties.KisIndex;
import io.saiden.economyhelper.config.EconomyHelperProperties.UsSymbol;
import io.saiden.economyhelper.config.EconomyHelperProperties;
import io.saiden.economyhelper.infrastructure.kis.KisCall;
import io.saiden.economyhelper.shared.domain.DailyBar;
import io.saiden.economyhelper.stock.application.port.out.DomesticStockClient;
import io.saiden.economyhelper.stock.application.port.out.StockClient;
import io.saiden.economyhelper.stock.application.port.out.StockDailyBarClient;
import io.saiden.economyhelper.stock.application.port.out.UsStockClient;
import io.saiden.economyhelper.stock.domain.ClassShare;
import io.saiden.economyhelper.stock.domain.StockQuote;
import io.saiden.economyhelper.stock.domain.StockSource;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

/**
 * 한국투자증권 시세 — <b>국내와 미국 이중화의 1순위</b>({@code StockService.DOMESTIC_ORDER}·{@code US_ORDER}).
 *
 * <p>이 봇에서 유일하게 <b>국내를 실시간으로</b> 주는 출처다. 2순위인 공공데이터포털은 전일
 * 종가뿐이라 오전 9시 브리핑에 어제 값이 나간다.
 *
 * <p>경로 전부 모의 계정으로 실제 호출해 확정했다(2026-08-18·08-21). 응답 모양이 서로 달라
 * <b>스키마를 나눠 둔다</b>({@link KisStockResponses}) — 하나로 뭉치면 어느 필드가 어느 경로 것인지 사라진다.
 *
 * <table>
 *   <tr><th>무엇</th><th>tr_id</th><th>현재가</th><th>등락률</th></tr>
 *   <tr><td>국내 종목</td><td>{@code FHKST03010100}</td><td>{@code stck_prpr}</td><td>{@code prdy_ctrt}</td></tr>
 *   <tr><td>국내 지수</td><td>{@code FHKUP03500100}</td><td>{@code bstp_nmix_prpr}</td><td>{@code bstp_nmix_prdy_ctrt}</td></tr>
 *   <tr><td>미국 종목</td><td>{@code HHDFS76200200}</td><td>{@code last}</td><td><b>없다</b> — 계산한다</td></tr>
 *   <tr><td>미국 지수</td><td>{@code FHKST03030100}</td><td>{@code ovrs_nmix_prpr}</td><td>{@code prdy_ctrt}</td></tr>
 * </table>
 *
 * <p><b>실측으로 확인한 함정 넷.</b>
 *
 * <ol>
 *   <li><b>지수 등락률 필드 이름이 종목과 다르다.</b> 국내 지수만 {@code bstp_nmix_prdy_ctrt}다 —
 *       종목 이름({@code prdy_ctrt})으로 읽으면 조용히 {@code null}이 되어 등락률이 사라진다
 *   <li><b>국내 지수 이름을 화면에 쓸 수 없다.</b> {@code hts_kor_isnm}이 코스피는
 *       {@code "종합"}, 코스닥은 {@code "KOSDAQ"}으로 온다(실측) — 하나는 무엇의 종합인지
 *       모르고 하나는 로마자다. 버리고 설정 이름을 쓴다
 *   <li><b>미국 종목에 달러 등락률 필드가 없다.</b> {@code t_xrat}은 <b>원화 환산가</b> 기준이라
 *       달러 등락률이 아니다. {@code last}와 {@code base}(전일 종가)로 직접 낸다
 *   <li><b>에러가 HTTP 200 본문에 온다</b>({@code rt_cd=1}). {@link KisCall}이 막는다
 * </ol>
 *
 * <p><b>시각 필드를 주지 않는다</b>(미국 종목엔 날짜조차 없다). 오늘 값이면 {@code at}은 <b>읽은
 * 시각</b>이고 {@code realtime=true}다 — {@code KisFxClient}가 이미 세운 규칙이다. 캐시가
 * 1분이라 표시 오차도 그 안이다. 오늘 값이 아닌지는 국내·지수는 일봉 날짜({@link KisQuoteSupport#basisOf}), 미국 종목은
 * 뉴욕 정규장 달력({@link KisUsQuotes#usStockQuote})으로 가른다.
 *
 * <p><b>못 주는 것은 던진다.</b> 설정에 KIS 대응이 없는 미국 심볼, 업종코드가 없는 지수가
 * 그렇다 — 빈 값을 돌려주면 {@code StockService}가 폴백하지 못하고 그대로 빈손이 나간다.
 * 이 둘은 <b>호출도 하지 않는다</b>: 어차피 만들 수 없는 요청이라 호출 간격(1초)만 축낸다.
 *
 * <p><b>이 클래스는 창구다.</b> 캐시·브레이커가 붙는 공개 메서드만 여기 두고 본문은 국내
 * ({@link KisDomesticQuotes})·미국({@link KisUsQuotes}, 거래소 탐색 포함)·일봉 캐시 채우기({@link KisDailySeries})로
 * 나눴다. 그쪽은 빈이 아니라 이 빈이 만들어 드는 객체라 <b>프록시를 거치는 호출은 나누기 전과 같다</b> —
 * 공개 메서드끼리 서로 부르지 않는다.
 */
@Component
public class KisStockApi implements DomesticStockClient, UsStockClient, StockDailyBarClient {

    /** 시장 구분. {@code J}가 국내 주식, {@code U}가 국내 업종, {@code N}이 해외지수다. */
    static final String KRX_STOCK = "J";

    private final KisDomesticQuotes domestic;
    private final KisUsQuotes us;

    /**
     * @param properties <b>지수 조회 키 표만</b> 여기서 온다 — 국내는 업종코드
     *                   ({@code digest.indices}), 미국은 KIS 심볼({@code market.kis.us-indices}).
     *                   ⚠️ <b>미국 <i>종목</i>은 표를 타지 않는다.</b> 거래소를 스스로 찾는다
     *                   (NAS → NYS → AMS, 30일 기억). 브리핑 목록({@code digest.us-symbols})이 이 표를
     *                   겸하면 목록에 없는 심볼을 통째로 거절한다
     * @param caches     시세 응답의 일별 행으로 차트 캐시를 미리 채운다({@link KisDailySeries}). {@code null}이면 안 채운다
     */
    public KisStockApi(KisCall kis, Clock clock, EconomyHelperProperties properties,
                       KisExchangeCache exchanges, CacheManager caches) {
        Digest digest = properties == null ? null : properties.digest();
        Map<String, Index> indices = byKey(digest == null ? null : digest.indices(), Index::name);
        List<KisIndex> configured = properties == null || properties.market() == null
                || properties.market().kis() == null ? null : properties.market().kis().usIndices();
        Map<String, String> usIndices = configured == null ? Map.of() : configured.stream()
                .collect(Collectors.toUnmodifiableMap(KisIndex::symbol, KisIndex::kisSymbol));
        KisQuoteSupport support = new KisQuoteSupport(clock);
        KisDailySeries series = new KisDailySeries(caches);
        this.domestic = new KisDomesticQuotes(kis, support, series, indices);
        this.us = new KisUsQuotes(kis, clock, support, series, usIndices, exchanges);
    }

    /** 설정이 비어 있어도(테스트·최소 구성) 돌아야 한다 — 표가 없으면 KIS가 덜 맡을 뿐이다. */
    private static <T> Map<String, T> byKey(List<T> values, Function<T, String> key) {
        return values == null ? Map.of()
                : values.stream().collect(Collectors.toUnmodifiableMap(key, value -> value));
    }

    @Override
    public StockSource source() {
        return StockSource.KIS;
    }

    /** 설정 표({@code digest.indices})의 이름이면 안다 — 업종코드가 거기 있다. */
    @Override
    public boolean knowsIndex(String name) {
        return domestic.knowsIndex(name);
    }

    /**
     * 국내 종목 일봉 — <b>차트가 그리는 것.</b>
     *
     * <p><b>평상시에는 KIS를 안 부른다</b> — {@link #stock}이 같은 엔드포인트를 차트 창으로 불러 받은
     * {@code output2}를 이 캐시 칸에 미리 넣는다({@link KisDailySeries#seedSeries}). 캐시 <b>항목</b>은 합치지 않는다 —
     * 시세(1분)와 일봉은 수명이 다르다(ADR-0007). 여기까지 오는 것은 시세 없이 차트만 물을 때다.
     *
     * <p>⚠️ <b>{@code 0.00}은 값이 아니다.</b> 없는 종목코드에 에러가 아니라 0이 오므로
     * 그대로 그리면 차트가 0으로 절벽을 그린다 — {@code DailySeries}가 걸러낸다.
     */
    @Cacheable(cacheNames = CacheNames.STOCK_SERIES, key = "'stock:' + #code", unless = "#result.isEmpty()")
    @CircuitBreaker(name = "kisStock")
    @Override
    public List<DailyBar> dailyBars(String code) {
        return domestic.dailyBars(code);
    }

    /**
     * 국내 지수 일봉 — 코스피·코스닥.
     *
     * <p>{@link #index}가 부르는 그 엔드포인트가 {@code output2}에 일자별 배열을 함께 준다
     * (실측: {@code {"stck_bsop_date":"20260818","bstp_nmix_prpr":"6869.83"}}).
     * {@link #dailyBars}와 같은 이유로 시세 캐시에 합치지 않는다 — 그쪽은 1분이고 이쪽은 하루다.
     *
     * <p>⚠️ <b>업종코드가 있어야 한다.</b> KIS에는 지수명 검색이 없어 코드 없이는 만들 수 있는
     * 요청이 아예 없다. 그래서 <b>이름을 설정 표에서 찾아 코드로 바꾼다</b> — 부르는 쪽은
     * 이름만 알면 된다.
     *
     * <p>그래서 {@code /stock 코스피}도 차트가 붙는다. <b>설정 표에 없는 지수</b>만 차트가 없다
     * (그때만 아래에서 던진다).
     */
    @Cacheable(cacheNames = CacheNames.STOCK_SERIES, key = "'index:' + #name", unless = "#result.isEmpty()")
    @CircuitBreaker(name = "kisStock")
    @Override
    public List<DailyBar> dailyBarsOfIndex(String name) {
        return domestic.dailyBarsOfIndex(name);
    }

    /**
     * 미국 일봉 — <b>지수와 종목이 갈린다.</b>
     *
     * <p>지수는 {@link KisUsQuotes#usIndexSeries}(해외지수 경로 · 표가 유일한 길), 종목은
     * {@link KisUsQuotes#usStockSeries}(종목 전용 경로 · 거래소를 안다).
     *
     * <p>⚠️ <b>지수만 표를 탄다.</b> {@code ^IXIC}는 KIS가 모르고 {@code COMP}여야 한다.
     * 규칙이 없어 표가 유일한 길이고, <b>표에 없는 지수는 차트가 없다</b>({@link Unsupported}).
     *
     * <p>어느 쪽이든 <b>못 구하면 던진다</b> — 부르는 쪽이 사진만 빼고 값을 내보낸다
     * ({@code Charts.of}가 잡는다). 그 자리에 로그를 한 줄 남기는 것이 「KIS가 그 심볼을
     * 모른다」와 「차트를 아예 안 물었다」를 가르는 유일한 단서다.
     */
    @Cacheable(cacheNames = CacheNames.STOCK_SERIES, key = "'us:' + #symbol", unless = "#result.isEmpty()")
    @CircuitBreaker(name = "kisStock")
    @Override
    public List<DailyBar> dailyBarsOfUs(String symbol) {
        return us.dailyBars(symbol);
    }

    @Override
    @Cacheable(cacheNames = CacheNames.KIS_QUOTE, key = "'stock:' + #code")
    @CircuitBreaker(name = "kisStock")
    public StockQuote stock(String code) {
        return domestic.stock(code);
    }

    @Override
    // 캐시 키는 코드가 아니라 이름이다. 검색 경로는 코드를 비워 보내므로(설정에서 채운다)
    // 코드로 잡으면 코드 없는 지수가 전부 한 칸을 나눠 쓰게 된다
    @Cacheable(cacheNames = CacheNames.KIS_QUOTE, key = "'index:' + #index.name()")
    @CircuitBreaker(name = "kisStock")
    public StockQuote index(Index index) {
        return domestic.index(index);
    }

    @Override
    @Cacheable(cacheNames = CacheNames.KIS_QUOTE, key = "'us:' + #symbol.symbol()")
    @CircuitBreaker(name = "kisStock")
    public StockQuote quote(UsSymbol symbol) {
        return us.quote(symbol);
    }

    /**
     * KIS가 받는 미국 심볼 — <b>클래스 주식의 구분자는 {@code /}다</b>({@code BRK.B}·{@code BRK-B} → {@code BRK/B}).
     *
     * <p>실측(2026-10-03, KIS 해외 마스터 {@code nysmst.cod}): {@code BRK/A}·{@code BRK/B}·{@code ABR/D}처럼 적는다.
     * 사용자·LLM이 쓰는 점·하이픈 표기로 물으면 어느 거래소에도 없다. 그 밖의 심볼은 그대로다.
     */
    static String kisSymbol(String symbol) {
        return ClassShare.of(symbol).map(ClassShare::kis).orElse(symbol);
    }

    /**
     * <b>애초에 만들 수 없는 요청</b> — KIS의 장애가 아니다.
     *
     * <p>둘뿐이다. <b>업종코드가 없는 지수</b>(KIS에 지수명 검색이 없다)와 <b>KIS의 해외 표에
     * 없는 심볼</b>(지수는 표가 유일한 길이고, 종목 일봉은 거래소를 다 훑어도 {@code output2}가
     * 빈 배열로 온다). 어느 쪽도 다시 물어서 낫지 않고, <b>같은 입력이면 영원히 같은 실패</b>다.
     *
     * <p>⚠️ <b>타입을 따로 두는 이유는 브레이커다.</b> 이 실패가 {@code kisStock}에 쌓여 열리면
     * 멀쩡한 KIS 호출 전부가 함께 막힌다. 게다가 이 실패는 <b>HTTP 호출 없이</b> 나고(표를 못
     * 찾으면 그 자리에서 던진다) <b>캐시되지 않아 매번 세어지므로</b>, 비율이 금세 실패 쪽으로
     * 기운다. 브레이커 산수는 → ADR-0001.
     *
     * <p><b>던지는 것은 그대로다.</b> 빈 값을 돌려주면 {@code StockService}가 폴백하지 못하고
     * 그대로 빈손이 나간다 — 바꾼 것은 <b>세는 방식</b>뿐이다. 「모른다」({@link StockClient.NotFound})이므로
     * 출처가 전부 이것으로 끝나면 {@code /stock}은 「잠시 후 다시」가 아니라 「못 찾음」으로 답한다.
     *
     * <p>⚠️ 이름({@code KisStockApi$Unsupported})이 {@code application.yml}의 {@code ignoreExceptions}에 적혀 있다 —
     * 옮기면 그쪽도 함께 고친다.
     */
    public static final class Unsupported extends StockClient.NotFound {

        public Unsupported(String message) {
            super(message);
        }
    }

    /**
     * <b>아는 종목인데 정규장이 끝난 종가를 확인하지 못했다</b> — {@link Unsupported}와 달리 「모른다」가 아니다.
     *
     * <p>「모른다」로 던지면 2순위 FMP가 402(요금제 밖)일 때 실제 종목이 「찾지 못했습니다」로 나간다.
     * {@code Unsupported}처럼 {@code application.yml}의 {@code ignoreExceptions}에 적혀 있다.
     */
    public static final class CloseUnconfirmed extends IllegalStateException {

        public CloseUnconfirmed(String message) {
            super(message);
        }
    }
}
