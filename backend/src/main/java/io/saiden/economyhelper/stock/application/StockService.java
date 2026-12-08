package io.saiden.economyhelper.stock.application;

import io.saiden.economyhelper.config.EconomyHelperProperties.Index;
import io.saiden.economyhelper.config.EconomyHelperProperties.UsSymbol;
import io.saiden.economyhelper.shared.domain.DailyBar;
import io.saiden.economyhelper.shared.support.Chars;
import io.saiden.economyhelper.shared.support.Concurrently;
import io.saiden.economyhelper.shared.support.Failover;
import io.saiden.economyhelper.shared.support.FailureReason;
import io.saiden.economyhelper.shared.support.QueryNormalizer;
import io.saiden.economyhelper.stock.application.port.out.DomesticOutlookClient;
import io.saiden.economyhelper.stock.application.port.out.DomesticStockClient;
import io.saiden.economyhelper.stock.application.port.out.StockClient;
import io.saiden.economyhelper.stock.application.port.out.StockDailyBarClient;
import io.saiden.economyhelper.stock.application.port.out.StockNameSearch;
import io.saiden.economyhelper.stock.application.port.out.StockQueryResolver;
import io.saiden.economyhelper.stock.application.port.out.UsDividendClient;
import io.saiden.economyhelper.stock.application.port.out.UsOutlookClient;
import io.saiden.economyhelper.stock.application.port.out.UsStockClient;
import io.saiden.economyhelper.stock.domain.ClassShare;
import io.saiden.economyhelper.stock.domain.Listing;
import io.saiden.economyhelper.stock.domain.ResolvedStock;
import io.saiden.economyhelper.stock.domain.StockOutlook;
import io.saiden.economyhelper.stock.domain.StockQuote;
import io.saiden.economyhelper.stock.domain.StockSource;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * {@code /stock {검색어}} — 검색어를 종목으로 옮기고 시세를 가져온다.
 *
 * <p><b>후보를 고르는 데는 LLM을 쓰지 않는다.</b> API가 시가총액을 함께 주기 때문이다.
 * 실측에서 6개 중 5개가 시총 정렬만으로 정답이었고, 우선주·자회사를 정확히 제쳤다:
 *
 * <table>
 *   <tr><th>검색어</th><th>후보</th><th>1위(시총)</th><th>제친 것</th></tr>
 *   <tr><td>삼성</td><td>26</td><td>삼성전자</td><td>삼성전자우</td></tr>
 *   <tr><td>현대차</td><td>5</td><td>현대차</td><td>현대차2우B</td></tr>
 *   <tr><td>카카오</td><td>4</td><td>카카오</td><td>카카오뱅크</td></tr>
 * </table>
 *
 * {@code CryptoService}에서 24시간 거래대금이 하는 일과 같다 — 후보를 좁힌 뒤
 * 인기도 신호로 하나를 고른다.
 *
 * <p>실패한 하나는 {@code 네이버}였다. <b>상장명이 {@code NAVER}(로마자)</b>라 한글로는
 * 안 걸린다. 그 자리를 {@link StockQueryResolver}(LLM)가 메운다 — 약칭({@code 삼전})과
 * 자연어 군더더기({@code 오늘 삼성전자 주가})도 같은 장치가 처리한다.
 *
 * <p><b>지수도 같은 명령으로 받는다.</b> {@code /stock 코스피}는 종목이 아니라 지수 조회로 간다 —
 * 별도 명령을 만들지 않은 건 사용자가 "주가"와 "지수"를 굳이 구분해 치지 않기 때문이다.
 *
 * <p><b>이중화는 국내와 미국이 따로다</b>({@link #DOMESTIC_ORDER}·{@link #US_ORDER}).
 * 어느 쪽인지는 {@link StockQueryResolver}가 판단한다. {@code FxService}와 같은 규칙으로
 * <b>이 클래스가 순서를 정하고</b>, 클라이언트는 값을 주거나 던진다.
 */
@Service
public class StockService {

    private static final Logger log = LoggerFactory.getLogger(StockService.class);

    /**
     * 국내 시도 순서. 앞이 1순위다.
     *
     * <p><b>한국투자증권만 실시간을 준다.</b> 공공데이터포털은 전일 종가뿐이라, 폴백이
     * 일어나면 값의 성격 자체가 내려앉는다 — 그 사실은 화면의 출처와 기준 줄이 밝힌다.
     *
     * <p><b>제약이 적은 쪽이 뒤에 선다.</b> KIS는 앱키와 초당 한도가 있고, 공공데이터포털은
     * 하루 1만 회에 종목명 검색까지 된다.
     */
    private static final List<StockSource> DOMESTIC_ORDER =
            List.of(StockSource.KIS, StockSource.DATA_GO);

    /**
     * 미국 시도 순서. <b>2순위가 FMP인 이유는 무료 티어가 한국 종목을 못 주기 때문이다</b>
     * ({@code 005930.KS}가 402). 그래서 국내 폴백 자리에는 설 수 없고 여기에만 선다.
     */
    private static final List<StockSource> US_ORDER =
            List.of(StockSource.KIS, StockSource.FMP);

    private final List<DomesticStockClient> domestic;
    private final List<UsStockClient> us;
    private final StockNameSearch names;
    private final StockListings listings;
    private final StockQueryResolver resolver;
    private final DomesticOutlookClient outlooks;
    private final UsOutlookClient usOutlooks;

    /** 미국 배당 — FMP 허용목록 밖 심볼도 준다. {@link #usOutlookOf}가 전망과 합친다. */
    private final UsDividendClient dividends;

    /**
     * 일봉을 주는 출처 — <b>이중화되지 않는다.</b> 공공데이터포털은 날짜당 호출 하나라 열나흘이면
     * 열네 번이고, KIS는 한 호출로 {@code output2}를 통째로 준다. 그래서 SPI 목록이 아니라
     * 그 하나를 직접 든다 — 이름 검색에 공공데이터포털을 직접 드는 것과 같은 자리다.
     */
    private final StockDailyBarClient kisSeries;

    /**
     * @param names    이름으로 찾는 <b>둘째</b> 길 — 공공데이터포털(주식·ETF, 전일 종가). 한국투자증권에
     *                 종목명 검색이 없어서(조회가 언제나 코드 → 이름 방향이다) SPI가 아니라 직접 든다
     * @param listings 이름으로 찾는 <b>첫째</b> 길 — KIS 종목 마스터의 「이름 → 코드」 색인. 코드를
     *                 주므로 1순위 시세(실시간)·전망·차트가 전부 붙는다. 이것도 이중화 상대가 없다
     */
    public StockService(List<DomesticStockClient> domestic, List<UsStockClient> us,
                        StockNameSearch names, StockListings listings, StockQueryResolver resolver,
                        DomesticOutlookClient outlooks, UsOutlookClient usOutlooks,
                        UsDividendClient dividends, StockDailyBarClient kisSeries) {
        // 순서는 여기서 정한다 — 주입 순서에 딸려 가면 클래스 이름을 바꾸다 뒤집힌다
        this.domestic = Failover.order(domestic, DOMESTIC_ORDER, StockClient::source);
        this.us = Failover.order(us, US_ORDER, StockClient::source);
        // ⚠️ 순서 목록 **둘을 함께** 본다. 하나만 보면 거짓 경보가 난다 — FMP는 국내 순서에서
        //    일부러 빠져 있다(무료 티어가 한국 종목을 402로 막는다). 어느 목록에도 없는 것만
        //    구성 실수다. 기동을 막지 않고 로그로 남긴다.
        // ⚠️ **클라이언트 목록도 둘을 다 넘긴다** — 주입 목록이 타입으로 갈려 있어
        //    (DomesticStockClient / UsStockClient) 하나만 넘기면 미국 전용 구현이 감사에서 빠진다
        Stream.of(
                        Failover.unordered(domestic, StockClient::source, DOMESTIC_ORDER, US_ORDER),
                        Failover.unordered(us, StockClient::source, DOMESTIC_ORDER, US_ORDER))
                .flatMap(List::stream)
                .forEach(dropped -> log.error(
                        "[stock] {} 클라이언트가 어느 순서에도 없어 영영 안 불립니다", dropped.source()));
        this.names = names;
        this.listings = listings;
        this.resolver = resolver;
        this.outlooks = outlooks;
        this.usOutlooks = usOutlooks;
        this.dividends = dividends;
        this.kisSeries = kisSeries;
    }

    /**
     * 시세만 — <b>테스트 편의다.</b> 운영 코드는 전망·차트까지 붙는 {@link #answer}를 쓴다.
     *
     * @return 시가총액 1위 후보의 시세. 걸리는 종목이 없으면 {@link Optional#empty()}
     * @throws Unavailable 출처가 장애로 실패해 찾지 못했을 때({@link #answer})
     */
    Optional<StockQuote> quote(String query) {
        return answer(query).map(Answer::quote);
    }

    /**
     * 시세와 <b>전망</b>을 함께 — {@code /stock} 검색이 쓴다.
     *
     * <p>전망을 여기서 붙이는 이유는 <b>종목코드가 여기까지만 있기 때문</b>이다({@link Answer} 참고).
     *
     * <p>종목코드 모양이 아니면 검색 한 번({@link StockLookup})이 해석기와 원문으로 길을 고른다.
     *
     * @return 찾은 답. 어느 길로도 못 찾았고 출처가 「모른다」고만 했으면 {@link Optional#empty()}
     * @throws Unavailable 어느 길로도 못 찾았는데 그 사이 출처 장애가 있었을 때 — 「못 찾음」이라 단정할 수 없다
     */
    public Optional<Answer> answer(String query) {
        String key = QueryNormalizer.normalize(query);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        // 정규화한 형태는 한 번만 만든다 — 코드·티커·색인이 같은 목록을 본다
        List<String> forms = QueryNormalizer.forLookup(query);

        // 첫 자가 숫자인 영숫자 여섯은 종목코드 그 자체다 — LLM에게 물어볼 것이 없다.
        // 아침 브리핑이 answersOf로 쓰는 경로와 같은 길이고, 결과도 같아야 한다
        Optional<String> code = directCode(forms);
        if (code.isPresent()) {
            // 없는 코드라고 이름 검색으로 넘기지 않는다 — 그 모양은 종목명일 수 없다
            return stockAnswer(code.get());
        }

        // 나머지는 해석기를 거치는 검색이다 — 검색어·형태·장애 기록을 한 번의 검색이 함께 든다
        return new StockLookup(this, resolver, listings, query, key, forms).run();
    }

    /** 국내 지수 하나 — 전망은 없고(낼 주체가 없다) 차트 열쇠는 그 이름이다. */
    Optional<Answer> indexAnswer(String name) {
        return index(new Index(name, null)).map(quote -> new Answer(quote, null, Series.domesticIndex(name)));
    }

    /**
     * 검색어가 곧 종목코드인 경우.
     *
     * <p>{@code 005930 주가}처럼 군더더기가 붙은 형태도 잡아야 하므로
     * {@link QueryNormalizer#forLookup}이 만든 두 형태를 다 본다.
     */
    private static Optional<String> directCode(List<String> forms) {
        return forms.stream()
                .filter(Listing::codeShaped)
                .map(form -> form.toUpperCase(Locale.ROOT))
                .findFirst();
    }

    /** 설정에 박힌 국내 지수 이름인가 — 출처 중 하나라도 알면 지수다. */
    boolean knowsIndex(String form) {
        return domestic.stream().anyMatch(client -> client.knowsIndex(form));
    }

    /** 미국 종목·지수 하나. <b>지수</b>는 설정에 KIS 심볼이 있으면 1순위가 맡고 없으면 FMP로 간다.
     * <b>종목</b>은 표를 타지 않는다 — KIS가 거래소를 스스로 찾는다. */
    private Optional<StockQuote> usQuote(ResolvedStock resolved) {
        if (!resolved.hasCode()) {
            // 미국은 이름으로 되짚을 경로가 없다 — search-name은 프랑크푸르트 상장이 먼저 걸린다
            log.info("[stock] '{}'의 티커를 특정하지 못했습니다", resolved.name());
            return Optional.empty();
        }
        return usQuote(new UsSymbol(resolved.code(), displayName(resolved)));
    }

    /**
     * 브리핑의 국내 종목 — 종목코드를 이미 안다(설정에 박혀 있다). 시세와 전망을 함께,
     * <b>종목마다 따로 실패한다.</b>
     */
    public List<Answer> answersOf(List<String> codes) {
        return codes.stream().map(code -> orEmpty(() -> stockAnswer(code))).flatMap(Optional::stream).toList();
    }

    /**
     * 지수를 이미 아는 경우 — 아침 브리핑처럼 설정에 박힌 지수들이 여기로 온다.
     *
     * <p>{@link #answersOf}와 같은 모양으로 <b>지수마다 따로 실패한다</b> —
     * 코스닥이 안 나온다고 코스피까지 빠질 이유가 없다.
     */
    public List<StockQuote> indicesOf(List<Index> indices) {
        return indices.stream().map(index -> orEmpty(() -> index(index))).flatMap(Optional::stream).toList();
    }

    /**
     * 미국 심볼을 이미 아는 경우 — 아침 브리핑의 나스닥·S&amp;P500·시총 상위가 여기로 온다.
     *
     * <p>전망도 붙인다 — 요구가 「검색 <b>및 알림</b> 때 보여 준다」다. 지수는
     * {@link #withUsOutlook}이 알아서 걸러내므로 심볼 목록을 나눠 둘 필요가 없다.
     *
     * <p>대가는 브리핑의 미국 <b>종목</b> 수 × FMP <b>2회</b>({@code price-target-consensus}·
     * {@code earnings}) + Polygon 1회(배당). 실측 설정은 둘(엔비디아·애플)이고 FMP 한도가 250회다.
     * 12시간 캐시라 그 사이 검색은 호출을 나눠 쓴다.
     *
     * <p>심볼마다 겹쳐 묻는다 — KIS 시세는 간격 문이 어차피 줄 세우고, 그사이 앞 종목의 FMP·Polygon
     * 전망 대기(실측 ~1.7초)가 뒤 종목의 KIS 차례와 겹친다. 결과 순서는 {@code symbols} 그대로다.
     */
    public List<Answer> usAnswersOf(List<UsSymbol> symbols) {
        return Concurrently.map(symbols, symbol -> orEmpty(() -> usAnswer(symbol)))
                .stream().flatMap(Optional::stream).toList();
    }

    /** 브리핑 경로 — 장애도 그 줄만 빠진다. 로그는 {@link #first}가 이미 남겼다. */
    private static <T> Optional<T> orEmpty(Supplier<Optional<T>> lookup) {
        try {
            return lookup.get();
        } catch (Unavailable e) {
            return Optional.empty();
        }
    }

    /**
     * 원문에서 <b>클래스 주식 티커</b>({@code BRK.B}·{@code brk-b}·{@code BRK/B})를 꺼내 점 표기로 맞춘다.
     *
     * <p>⚠️ {@link QueryNormalizer#forLookup}을 타면 구분자가 지워져 {@code BRKB}라는 없는 티커가 된다 — 그래서
     * 이것만은 원문 토큰을 본다. KIS 표기({@code /})로 바꾸는 것은 어댑터의 몫이다.
     */
    static Optional<String> classShare(String query) {
        if (query == null) {
            return Optional.empty();
        }
        // 줄바꿈·탭·전각 공백으로 띄운 「brk.b\n주가」도 낱말로 가른다
        return Chars.words(Normalizer.normalize(query, Normalizer.Form.NFKC)).stream()
                .map(ClassShare::of)
                .flatMap(Optional::stream)
                .findFirst()
                .map(ClassShare::dotted);
    }

    /**
     * 화면에 적을 이름 — <b>한글이 아니면 티커로 적는다.</b>
     *
     * <p>국내 종목·코인은 한글로 나가는데 미국만 영문 장문이면 같은 통에서 표기가 갈린다 —
     * {@code 애플}을 물었는데 {@code Apple Inc.}가 돌아오는 그 자리다. LLM이 한국어 이름을
     * 주면 그것을 쓰고, 영문을 주면 <b>티커</b>가 짧고 일관된다({@link StockLookup#usByTicker}가 이미
     * 티커를 이름으로 쓴다).
     *
     * <p>⚠️ <b>이 판단을 프롬프트에 맡기지 않는다.</b> 「name은 사용자가 부른 이름으로」를 넣으면
     * 실측에서 <b>{@code 삼전}과 {@code 나스닥}이 빈손</b>이 된다 — 코드로 정할 수 있는 것은 코드로 정한다.
     */
    private static String displayName(ResolvedStock resolved) {
        String name = resolved.name();
        if (name == null || name.isBlank()) {
            return resolved.code();
        }
        // 한글이 한 자라도 있으면 화면에 그대로 쓴다
        if (QueryNormalizer.hasHangul(name)) {
            return name;
        }
        // ⚠️ 지수는 예외다 — 티커({@code ^GSPC})는 짧지도 읽히지도 않는다. 「S&P 500」이 그 지수의 이름이다
        return UsSymbol.isIndex(resolved.code()) ? name.strip() : resolved.code();
    }

    /** 검색으로 찾은 미국 종목. 브리핑은 {@link #usAnswersOf}로 들어와 같은 자리에서 만난다. */
    Optional<Answer> usAnswer(ResolvedStock resolved) {
        return withUsOutlook(usQuote(resolved), resolved.code());
    }

    Optional<Answer> usAnswer(UsSymbol symbol) {
        return withUsOutlook(usQuote(symbol), symbol.symbol());
    }

    /**
     * 시세에 전망을 붙인다 — <b>지수에는 붙이지 않는다.</b>
     *
     * <p>목표주가·실적발표일·배당은 증권사·기업이 <b>기업</b>에 대해 내는 것이다. {@code ^IXIC}에
     * 목표가를 낼 주체가 없고 지수는 배당을 주지 않으므로 부르지 않는다 — 호출을 아끼는 것이
     * 아니라 있을 수 없는 값을 묻지 않는 것이다.
     *
     * <p>검색과 브리핑이 <b>이 한 자리를 나눠 쓴다.</b> 두 벌로 두면 「지수를 걸러낸다」가
     * 두 곳에 적히고 한쪽만 고쳐지는 날이 온다.
     */
    private Optional<Answer> withUsOutlook(Optional<StockQuote> quote, String symbol) {
        if (quote.isEmpty()) {
            return Optional.empty();
        }
        // 지수에는 전망을 안 붙이지만 차트는 붙는다(둘의 조건이 다르다)
        boolean index = quote.get().currency().isIndex();
        return quote.map(found -> new Answer(found,
                index ? null : usOutlookOf(symbol), Series.us(symbol)));
    }

    /**
     * 미국 전망 — <b>출처 둘을 여기서 합친다.</b> 목표가·실적발표일은 FMP, <b>배당은 Polygon</b>이다.
     *
     * <p>⚠️ FMP 무료 티어는 배당도 허용목록 밖 심볼에 안 준다(실측 2026-09-08 열다섯 중 다섯 402) —
     * 근거는 ADR-0005.
     *
     * <p><b>둘을 따로 삼킨다.</b> 한쪽이 죽어도 다른 쪽은 나간다 — 둘 다 보충이므로 실패가 답을
     * 죽이지 않는다. 그래서 <b>배당만 있는 답</b>(허용목록 밖 심볼)과 <b>배당만 없는 답</b>
     * (Polygon 장애)이 둘 다 정상이다.
     *
     * <p>{@link #outlookOf}와 같은 이유로 삼키는 일이 여기 있다 — 클라이언트가 삼키면 브레이커가
     * 정상 반환을 보고 성공을 센다.
     */
    private StockOutlook usOutlookOf(String symbol) {
        // FMP(전망)와 Polygon(배당)은 서로를 기다릴 이유가 없다 — 겹쳐 부른다. 한도는 각자 그대로다
        Concurrently.Pair<StockOutlook, StockOutlook.Dividend> both =
                Concurrently.both(() -> usTargetsOf(symbol), () -> usDividendOf(symbol));
        StockOutlook outlook = both.first();
        StockOutlook.Dividend dividend = both.second();
        StockOutlook merged = outlook == null
                ? new StockOutlook(null, null, dividend)
                : new StockOutlook(outlook.earningsDate(), outlook.targetPrice(), dividend);
        return merged.isEmpty() ? null : merged;
    }

    /** 목표가·실적발표일(FMP). 못 구하면 {@code null} — 시세는 그대로 나간다. */
    private StockOutlook usTargetsOf(String symbol) {
        try {
            return usOutlooks.outlook(symbol);
        } catch (RuntimeException e) {
            log.info("[stock] {} 전망 조회 실패 — 시세만 내보냅니다: {}", symbol, FailureReason.of(e));
            return null;
        }
    }

    /** 배당(Polygon). 없거나 못 구하면 {@code null} — 빈 값 객체는 캐시를 위한 것이고 화면에는 없는 것과 같다. */
    private StockOutlook.Dividend usDividendOf(String symbol) {
        try {
            StockOutlook.Dividend found = dividends.dividend(symbol);
            return found == null || found.isEmpty() ? null : found;
        } catch (RuntimeException e) {
            log.info("[stock] {} 배당 조회 실패 — 그 줄만 빠집니다: {}", symbol, FailureReason.of(e));
            return null;
        }
    }

    /**
     * 차트용 일봉 — <b>실패를 삼키지 않는다.</b>
     *
     * <p>부르는 쪽이 「차트만 빼고 보낸다」를 판단해야 하므로 던진다.
     */
    public List<DailyBar> dailyBarsOf(Series series) {
        return switch (series.kind()) {
            case DOMESTIC_STOCK -> kisSeries.dailyBars(series.key());
            case DOMESTIC_INDEX -> kisSeries.dailyBarsOfIndex(series.key());
            // 지수와 종목이 다른 엔드포인트다 — 한 경로로 덮었다가 PATH에서 물렸다
            // (KisUsQuotes.usStockSeries에 실측이 적혀 있다). 갈라내는 것은 그쪽이 한다
            case US -> kisSeries.dailyBarsOfUs(series.key());
        };
    }

    /** 국내 종목 하나 — <b>여기가 종목코드가 있는 유일한 자리</b>라 전망을 여기서 붙인다. */
    Optional<Answer> stockAnswer(String code) {
        return stockAnswer(code, fundByCode(code));
    }

    /** 코드만 있는 경로도 색인이 ETF·ETN이라고 알면 그렇게 넘긴다. 색인을 못 읽으면 거짓 — 둘 다 묻는다. */
    private boolean fundByCode(String code) {
        try {
            return listings.byCode(code).map(Listing::fund).orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * @param fund 색인이 ETF·ETN이라고 알려 줬나. 참이면 클라이언트가 <b>목표주가 조회만</b>
     *             건너뛴다 — 증권사가 목표가를 내는 것은 기업이라 ETF에 물으면 늘 0행이다.
     *             <b>배당은 묻는다</b>: ETF의 분배금이 같은 배당일정 응답에 온다(실측 2026-09-08, 코드가 보내는 ±180일 창 — KODEX 200(069500) 두 행).
     *             코드만 있는 경로는 색인에 코드를 대 본다({@link #fundByCode})
     */
    Optional<Answer> stockAnswer(String code, boolean fund) {
        return stock(code).map(quote ->
                new Answer(quote, outlookOf(code, fund), Series.domesticStock(code)));
    }

    /**
     * 그 종목의 목표주가·배당 — <b>못 구하면 {@code null}이고 시세는 그대로 나간다.</b>
     *
     * <p><b>삼키는 일이 클라이언트가 아니라 여기 있다</b> — 클라이언트가 삼키면 거기 걸린
     * {@code @CircuitBreaker}가 정상 반환을 보고 성공을 세어 영원히 안 열린다. 클라이언트는 던지고
     * <b>강등은 브레이커가 실패를 본 뒤 여기서</b> 한다.
     */
    private StockOutlook outlookOf(String code, boolean fund) {
        try {
            StockOutlook outlook = outlooks.outlook(code, fund);
            return outlook.isEmpty() ? null : outlook;
        } catch (RuntimeException e) {
            log.info("[stock] {} 전망 조회 실패 — 시세만 내보냅니다: {}", code, FailureReason.of(e));
            return null;
        }
    }

    private Optional<StockQuote> stock(String code) {
        return first(domestic, client -> client.stock(code), "종목 " + code);
    }

    private Optional<StockQuote> index(Index index) {
        return first(domestic, client -> client.index(index), "지수 " + index.name());
    }

    /**
     * ⚠️ <b>이름은 부른 쪽 것으로 갈아 끼운다.</b> 출처의 시세 캐시는 심볼로만 열쇠를 잡는데 담긴 값에는 처음 부른
     * 쪽의 이름이 들어 있다 — 그대로 두면 검색이 붙인 이름(「애플」)이 1분 동안 브리핑에 나가고, 그 반대도 된다.
     */
    private Optional<StockQuote> usQuote(UsSymbol symbol) {
        return first(us, client -> client.quote(symbol), "미국 " + symbol.symbol())
                .map(quote -> quote.named(symbol.name()));
    }

    /**
     * 이름 검색 — <b>이중화 상대가 없다.</b> 실패는 「그런 종목이 없다」가 아니므로 장애로 던진다 —
     * 부르는 쪽({@code StockLookup.Outages})이 기억하고 다음 수로 넘어가며, 전부 빈손일 때만 알린다.
     */
    Optional<StockQuote> byName(String name) {
        try {
            return names.byName(name);
        } catch (RuntimeException e) {
            log.warn("[stock] '{}' 이름 검색 실패: {}", name, FailureReason.of(e));
            throw new Unavailable("이름 검색 '" + name + "'", e);
        }
    }

    /**
     * <b>순서대로 시도하고 처음 성공한 것을 쓴다</b> — {@code FxService.usdToKrw}와 같은 모양이다.
     *
     * <p>성공하면 즉시 돌아가므로 <b>1순위가 살아 있는 한 2순위는 호출조차 되지 않는다.</b>
     * FMP 하루 250회를 헛되이 태우지 않는 것이 이 한 줄이다.
     *
     * @return 처음 성공한 값. 출처가 전부 「모른다」({@link StockClient.NotFound})였으면 빈 값
     * @throws Unavailable 전부 실패했는데 그중 하나라도 장애였을 때 — 그 출처는 알았을 수 있다
     */
    private static <T extends StockClient> Optional<StockQuote> first(
            List<T> clients, Function<T, StockQuote> call, String what) {
        AtomicReference<RuntimeException> outage = new AtomicReference<>();
        Optional<StockQuote> found = Failover.first(clients, call, (client, e) -> {
            // 다음 출처가 있으면 조용히 넘어간다. 이게 이중화가 하는 일이다
            log.warn("[stock] {} — {} 조회 실패, 다음 출처로 넘어갑니다: {}",
                    what, client.source().displayName(), FailureReason.of(e));
            if (!(e instanceof StockClient.NotFound)) {
                outage.compareAndSet(null, e);
            }
        });
        if (found.isEmpty()) {
            log.info("[stock] {}를 어느 출처에서도 가져오지 못했습니다", what);
            if (outage.get() != null) {
                throw new Unavailable(what, outage.get());
            }
        }
        return found;
    }
}
