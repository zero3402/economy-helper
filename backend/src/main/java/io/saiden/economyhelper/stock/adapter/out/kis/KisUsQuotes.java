package io.saiden.economyhelper.stock.adapter.out.kis;

import io.saiden.economyhelper.config.EconomyHelperProperties.UsSymbol;
import io.saiden.economyhelper.infrastructure.kis.KisCall;
import io.saiden.economyhelper.infrastructure.kis.KisChartPrice;
import io.saiden.economyhelper.infrastructure.kis.KisHeaders;
import io.saiden.economyhelper.infrastructure.kis.KisThrottle;
import io.saiden.economyhelper.shared.domain.Calendars;
import io.saiden.economyhelper.shared.domain.DailyBar;
import io.saiden.economyhelper.shared.domain.PercentChange;
import io.saiden.economyhelper.shared.domain.Price;
import io.saiden.economyhelper.shared.support.FailureReason;
import io.saiden.economyhelper.stock.adapter.out.kis.KisQuoteSupport.Basis;
import io.saiden.economyhelper.stock.adapter.out.kis.KisStockResponses.DailyChart;
import io.saiden.economyhelper.stock.adapter.out.kis.KisStockResponses.UsStock;
import io.saiden.economyhelper.stock.domain.StockQuote;
import io.saiden.economyhelper.stock.domain.StockSource;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 미국 종목·지수의 시세와 일봉, 그리고 <b>거래소 탐색</b>(NAS → NYS → AMS) — {@link KisStockApi}의 미국 쪽 본문이다.
 *
 * <p>빈이 아니다. 캐시·브레이커는 {@link KisStockApi}의 공개 메서드에 붙어 있고, 이 클래스는
 * 그 안에서 불린다 — 프록시 경계는 그대로다.
 */
final class KisUsQuotes {

    /** 로그는 나누기 전처럼 {@link KisStockApi} 이름으로 남긴다. */
    private static final Logger log = LoggerFactory.getLogger(KisStockApi.class);

    private static final String US_STOCK_PATH = "/uapi/overseas-price/v1/quotations/price-detail";
    /**
     * 미국 <b>종목</b> 일봉 — 지수 경로와 다른 곳이다({@link #usStockSeries} 참조).
     */
    private static final String US_STOCK_SERIES_PATH =
            "/uapi/overseas-price/v1/quotations/dailyprice";

    private static final String US_STOCK_TR = "HHDFS76200200";
    private static final String US_STOCK_SERIES_TR = "HHDFS76240000";

    /** 일봉을 달라는 뜻({@code GUBN}) — 1이 주봉, 2가 월봉이다. */
    private static final String DAILY = "0";

    /**
     * 수정주가로 받지 <b>않는다</b>({@code MODP=0}) — 국내 경로와 반대다.
     *
     * <p>{@code MODP=1}은 가장 최근 행까지 스케일해서 차트 끝값이 본문 시세와 어긋난다 —
     * 한 종목 값이 한 통에 두 개 찍힌다. 실측과 그 대가(액면분할)는 → ADR-0007.
     */
    private static final String RAW_PRICE = "0";

    /** 거래소 코드({@code price-detail}의 {@code EXCD}). 모르면 이 순서로 찾아본다. */
    private static final String NASDAQ = "NAS";
    private static final String NYSE = "NYS";
    private static final String AMEX = "AMS";

    /** 시장 구분 {@code N} — 해외지수. */
    private static final String OVERSEAS_INDEX = "N";

    private final KisCall kis;
    private final Clock clock;
    private final KisQuoteSupport support;
    private final KisDailySeries series;
    private final Map<String, String> usIndices;
    private final KisExchangeCache exchanges;

    /** @param usIndices 설정 표({@code market.kis.us-indices}) — 지수 심볼 → KIS 심볼. 종목은 표를 타지 않는다 */
    KisUsQuotes(KisCall kis, Clock clock, KisQuoteSupport support, KisDailySeries series,
                Map<String, String> usIndices, KisExchangeCache exchanges) {
        this.kis = kis;
        this.clock = clock;
        this.support = support;
        this.series = series;
        this.usIndices = usIndices;
        this.exchanges = exchanges;
    }

    StockQuote quote(UsSymbol symbol) {
        if (symbol.isIndex()) {
            String kisSymbol = usIndices.get(symbol.symbol());
            if (kisSymbol == null) {
                // ^DJI를 그대로 물으면 KIS는 모른다(.DJI여야 한다). 지수는 ^IXIC → COMP 같은
                // 규칙이 없어 표가 유일한 길이고, 표에 없으면 만들 요청이 아예 없다 —
                // 2순위가 맡는다(FMP 무료 티어는 미국 지수를 다 준다)
                throw new KisStockApi.Unsupported("KIS 심볼을 모르는 미국 지수입니다: " + symbol.symbol());
            }
            return usIndex(symbol, kisSymbol);
        }
        return usStock(symbol);
    }

    List<DailyBar> dailyBars(String symbol) {
        return UsSymbol.isIndex(symbol) ? usIndexSeries(symbol) : usStockSeries(symbol);
    }

    /** 미국 지수 일봉 — 표가 유일한 길이다. {@code ^IXIC}를 KIS는 {@code COMP}로 부른다. */
    private List<DailyBar> usIndexSeries(String symbol) {
        String kisSymbol = usIndices.get(symbol);
        if (kisSymbol == null) {
            throw new KisStockApi.Unsupported("KIS 심볼을 모르는 미국 지수입니다: " + symbol);
        }
        return KisDailySeries.barsOf(kis.get(DailyChart.class, KisChartPrice.TR_ID, "미국 지수 일봉 " + symbol,
                uri -> support.chartWindow(uri, KisChartPrice.PATH, OVERSEAS_INDEX, kisSymbol).build()));
    }

    /**
     * 미국 <b>종목</b> 일봉 — 거래소를 물어야 하는 대신 <b>종목을 안다.</b>
     *
     * <p>⚠️ <b>지수 경로({@code FHKST03030100})에 종목 심볼을 넣지 않는다</b> — 그 경로가 아는 종목은
     * 일부뿐이고, 모르는 종목은 에러가 아니라 {@code output2} 빈 배열로 온다(주가는 나오는데
     * 차트만 조용히 빠진다) → ADR-0007.
     *
     * <p>이 경로가 요구하는 {@code EXCD}는 이미 손에 있다 — {@link #usStock}이 찾아
     * {@link KisExchangeCache}에 30일 담고, 차트는 시세 다음에 조회된다. 평상시 추가 호출이 <b>0</b>이다.
     *
     * <p><b>창을 우리가 정하지 않는다.</b> 이 경로는 {@code BYMD}(비우면 최신)에서 뒤로 100행을
     * 준다 — {@code DailySeries.recent}가 열나흘로 줄이므로 그대로 받는다. 응답이 무거워지는
     * 것이 대가이고, 그 대신 {@code FID_INPUT_DATE_1/2} 계산이 없어진다.
     *
     * <p><b>지수 경로보다 하루 신선하다.</b> 이쪽은 오늘 진행 중인 거래일도 한 행으로 주는데
     * (실측 {@code 20260821}), 지수 경로는 전일까지만 줬다. 그래서 브리핑에서 지수 차트와
     * 종목 차트의 caption 기간이 하루 어긋날 수 있다 — <b>버그가 아니라 각자 가진 것이다</b>.
     * 오른쪽 끝이 「지금」이어야 한다는 규칙에는 이쪽이 더 맞는다.
     *
     * <p>거래소를 못 찾으면 <b>던진다</b> — 부르는 쪽이 사진만 빼고 값을 내보낸다.
     */
    private List<DailyBar> usStockSeries(String symbol) {
        Instant now = clock.instant();
        return overExchanges(symbol, "미국 종목 일봉 " + symbol, "응답에 칸이 없습니다",
                (exchange, what) -> usStockBarsAt(exchange, symbol, what, now),
                // 거래소가 틀리면 에러가 아니라 빈 배열이 온다 — 시세가 빈 문자열을 주는 것과 같다
                (exchange, found) -> found.isEmpty() ? Optional.empty() : Optional.of(found));
    }

    /**
     * 한 거래소의 미국 종목 일봉 — 그 거래소에 없는 종목이면 빈 목록이다.
     * 주간거래 봉(아직 오지 않은 뉴욕 날짜)은 뺀다 — {@link UsSession#charted}.
     */
    private List<DailyBar> usStockBarsAt(String exchange, String symbol, String what, Instant now) {
        return KisDailySeries.barsOf(kis.get(DailyChart.class, US_STOCK_SERIES_TR, what,
                uri -> uri.path(US_STOCK_SERIES_PATH)
                        // AUTH는 빈 값으로 보낸다 — 없으면 안 되고 값도 안 받는다
                        .queryParam("AUTH", "")
                        .queryParam("EXCD", exchange)
                        .queryParam("SYMB", KisStockApi.kisSymbol(symbol))
                        .queryParam("GUBN", DAILY)
                        // BYMD를 비우면 최신부터다 — 창을 우리가 계산하지 않는다
                        .queryParam("BYMD", "")
                        .queryParam("MODP", RAW_PRICE)
                        .build()), day -> UsSession.charted(day, now));
    }

    /** 해외지수 — 환율과 같은 엔드포인트·같은 스키마다. 다른 것은 시장 코드와 심볼뿐이다. */
    private StockQuote usIndex(UsSymbol symbol, String kisSymbol) {
        // 차트 창으로 부른다 — 국내와 같이 output2가 그대로 차트가 되어 지수 일봉 호출이 따로 안 나간다
        KisChartPrice response = kis.get(KisChartPrice.class, KisChartPrice.TR_ID,
                "미국 지수 " + symbol.name(),
                uri -> support.chartWindow(uri, KisChartPrice.PATH, OVERSEAS_INDEX, kisSymbol).build());
        KisChartPrice.Quote quote = response.output();

        Price price = KisQuoteSupport.require(quote == null ? null : quote.price(), "미국 지수 " + symbol.name());
        series.seedSeries("us:" + symbol.symbol(), response);
        // 일봉 날짜는 미국 날짜다 — 미국 달력의 오늘과 견준다
        LocalDate latest = response.latestDate();
        Instant now = clock.instant();
        // 장이 끝났으면 뉴욕 자정 전이라도 그날의 종가다 — 날짜만 견주면 오전 9시 브리핑에서 지수만 「지금」으로 나간다
        Basis basis = latest != null && !UsSession.isOpen(now) && UsSession.settled(latest, now)
                ? new Basis(KisHeaders.startOfDay(latest), false)
                : support.basisOf(latest, Calendars.NEW_YORK);
        return new StockQuote(symbol.name(), price, PercentChange.ofNullable(quote.changePercent()),
                StockQuote.Money.NONE, StockQuote.Market.US, StockSource.KIS,
                basis.at(), basis.live());
    }

    /**
     * 미국 종목 — <b>거래소를 스스로 찾는다.</b>
     *
     * <p><b>왜 탐색하는가.</b> {@code price-detail}은 {@code EXCD}를 요구하는데 사용자도 LLM도
     * 그걸 주지 않고, 2순위(FMP 무료 티어)는 심볼별 허용목록이라 {@code PATH}·{@code ORCL}·
     * {@code SNOW}가 전부 402다(실측) — KIS가 임의 심볼을 다 맡아야 한다.
     *
     * <p><b>빗나간 거래소가 에러로 오지 않는다.</b> {@code rt_cd=0}에 41개 필드가 다 오고
     * 값만 빈 문자열이다(실측). 없는 티커도 똑같다 — 그래서 "비었으면 다음 거래소"가 성립한다.
     *
     * <p>⚠️ <b>{@code AMS}를 빼지 않는다.</b> 「소형주 거래소」로만 보면 뺄 만하지만 KIS 분류에서
     * 그 칸은 <b>NYSE Arca 상장 ETF 전체</b>를 삼킨다 — 빼면 {@code /stock JEPI}·{@code SCHD}·
     * {@code SOXL}이 통째로 빈손이다. 거래소별 실측표는 → ADR-0001.
     *
     * <p><b>순서는 NAS → NYS → AMS다.</b> 흔한 것이 앞이라 평상시 비용은 그대로이고, 늘어나는
     * 것은 없는 심볼을 물었을 때의 1초뿐이다({@code min-interval} 1초). 찾은 거래소는
     * {@link KisExchangeCache}가 30일 기억하므로 <b>반복 검색 비용은 0</b>이다.
     */
    private StockQuote usStock(UsSymbol symbol) {
        return knownClose(symbol).orElseGet(() -> searched(symbol));
    }

    /**
     * 정규장 밖이고 거래소를 이미 알 때의 지름길 — 어차피 쓰지 않을 {@code last}를 묻지 않고 일봉만 받는다.
     *
     * @return 거래소를 모르거나, 정규장이거나, 마지막 종가가 최근 평일 것이 아니면 빈 값 — 현재가부터 찾는다.
     *         상장을 옮긴 종목은 옛 거래소에 옛 일봉이 남을 수 있다(평일 휴장일 뒤에는 한 번 더 묻는 것이 대가다)
     */
    private Optional<StockQuote> knownClose(UsSymbol symbol) {
        Instant now = clock.instant();
        String exchange = UsSession.isOpen(now) ? null : exchanges.of(symbol.symbol());
        if (exchange == null) {
            return Optional.empty();
        }
        List<DailyBar> settled = settled(usStockBarsAt(exchange, symbol.symbol(), "미국 종목 일봉 " + symbol.symbol(), now), now);
        if (settled.isEmpty() || settled.getLast().date().isBefore(UsSession.lastSettledWeekday(now))) {
            return Optional.empty();
        }
        series.seedBars("us:" + symbol.symbol(), settled);
        return Optional.of(closed(symbol, settled));
    }

    private StockQuote searched(UsSymbol symbol) {
        return overExchanges(symbol.symbol(), "미국 종목 " + symbol.symbol(),
                "응답에 현재가가 없습니다",
                (exchange, what) -> kis.get(UsStock.class, US_STOCK_TR, what,
                        uri -> uri.path(US_STOCK_PATH)
                                // AUTH는 빈 값으로 보낸다. 없으면 안 되고 값도 안 받는다
                                .queryParam("AUTH", "")
                                .queryParam("EXCD", exchange)
                                .queryParam("SYMB", KisStockApi.kisSymbol(symbol.symbol()))
                                .build()).output(),
                (exchange, quote) -> {
                    if (quote == null) {
                        return Optional.empty();
                    }
                    // 기준은 값이 온 그 거래소에만 묻는다 — 빈 거래소의 일봉까지 물으면 없는 티커 하나가 장 밖에서 KIS를 붙든다
                    return Price.of(quote.price()).map(price -> usStockQuote(symbol, exchange, price, quote));
                });
    }

    /**
     * 미국 <b>종목</b>의 시세와 기준 — {@code price-detail}에는 날짜가 없다({@link UsStock.Quote}).
     *
     * <p><b>실시간은 「정규장 시각이고 오늘 봉이 있다」일 때뿐이다.</b> 그때만 {@code last}·{@code base}를 쓴다.
     * 그 밖에는 {@code last}를 쓰지 않고 <b>일봉({@code dailyprice})의 정규장이 끝난 마지막 종가와 그 전 종가</b>로 답한다:
     * <ul>
     *   <li>정규장 밖의 {@code last}는 종가가 아닐 수 있다 — 한국 낮에는 KIS 미국 주간거래 체결이 {@code last}와
     *       다음 뉴욕 날짜의 봉으로 온다(실측 2026-12-09, {@link UsSession#settled}). 시간외도 같은 위험이 있다
     *   <li>정규장 시각에 오늘 봉이 없으면 장이 안 열린 날(평일 휴장일)이다 — 휴장일 표 없이 출처가 확인한 거래일로 가른다
     * </ul>
     * 종가일은 <b>출처가 확인한 거래일만 적는다.</b> 달력으로 날짜를 만들면 평일 휴장일이 종가일로 찍힌다(틀린 값).
     *
     * <p><b>종가를 확인하지 못하면</b> 정규장 시각에는 {@code last}를 실시간으로 내고(정규장 체결이다), 정규장 밖에는
     * <b>던진다</b> — 일봉 호출 실패는 그 예외 그대로(브레이커가 센다), 끝난 거래일이 없으면 {@link KisStockApi.CloseUnconfirmed}
     * (세지 않는다). 부르는 쪽이 다음 출처(FMP)로 넘어가거나 「잠시 후 다시」로 답한다. 받은 일봉은 시리즈 캐시에 심어 차트 조회({@link KisStockApi#dailyBarsOfUs})가
     * 다시 묻지 않게 한다. 정규장 중에는 캐시에 오늘 봉이 이미 있으면 묻지 않는다 — 시세 캐시가 끝날 때마다 1초를 쓰지 않는다.
     */
    private StockQuote usStockQuote(UsSymbol symbol, String exchange, Price price, UsStock.Quote quote) {
        Instant now = clock.instant();
        String key = "us:" + symbol.symbol();
        // 달러 등락률 필드가 없다. t_xrat은 원화 환산가 기준이라 쓰면 틀린 값이 나간다
        StockQuote live = usStock(symbol, price,
                PercentChange.between(quote.price(), quote.previousClose()).orElse(null), new Basis(now, true));
        boolean session = UsSession.isOpen(now);
        if (session && endsToday(series.cached(key), now)) {
            return live;
        }
        List<DailyBar> charted;
        try {
            charted = usStockBarsAt(exchange, symbol.symbol(), "미국 종목 일봉 " + symbol.symbol(), now);
        } catch (RuntimeException e) {
            if (session) {
                log.info("[kis] 미국 종목 {} 일봉을 못 받았습니다 — 정규장 시각이라 실시간으로 둡니다: {}",
                        symbol.symbol(), FailureReason.of(e));
                return live;
            }
            // 정규장 밖의 last는 주간거래·시간외 체결일 수 있다 — 종가를 확인 못 하면 내지 않는다(다음 출처로)
            throw e;
        }
        series.seedBars(key, charted);
        if (session && endsToday(charted, now)) {
            return live;
        }
        List<DailyBar> settled = settled(charted, now);
        if (settled.isEmpty()) {
            if (session) {
                return live;
            }
            // KIS가 이 종목의 끝난 거래일을 하나도 모른다 — 장애가 아니라 브레이커에 세지 않는다
            throw new KisStockApi.CloseUnconfirmed("KIS 미국 종목 " + symbol.symbol() + " 정규장이 끝난 일봉이 없어 종가를 확인하지 못합니다");
        }
        return closed(symbol, settled);
    }

    /** 정규장이 끝난 날의 봉만. */
    private static List<DailyBar> settled(List<DailyBar> bars, Instant now) {
        return bars.stream().filter(bar -> UsSession.settled(bar.date(), now)).toList();
    }

    /** 마지막 종가와 그 전 종가로 낸 (종가) 시세. */
    private static StockQuote closed(UsSymbol symbol, List<DailyBar> settled) {
        DailyBar close = settled.getLast();
        PercentChange change = settled.size() < 2 ? null
                : PercentChange.between(close.close(), settled.get(settled.size() - 2).close()).orElse(null);
        return usStock(symbol, KisQuoteSupport.require(close.close(), "미국 종목 " + symbol.symbol() + " 종가"),
                change, new Basis(KisHeaders.startOfDay(close.date()), false));
    }

    /** 이 일봉이 뉴욕 오늘 봉으로 끝나는가 — 정규장 시각에 오늘 봉이 없으면 장이 안 열린 날이다. */
    private static boolean endsToday(List<DailyBar> bars, Instant now) {
        return bars != null && !bars.isEmpty()
                && bars.getLast().date().isEqual(LocalDate.ofInstant(now, Calendars.NEW_YORK));
    }

    private static StockQuote usStock(UsSymbol symbol, Price price, PercentChange change, Basis basis) {
        return new StockQuote(symbol.name(), price, change, StockQuote.Money.USD, StockQuote.Market.US,
                StockSource.KIS, basis.at(), basis.live());
    }

    /**
     * <b>거래소를 순서대로 물어보고 처음 답한 곳을 기억한다</b> — 시세와 일봉이 함께 쓴다.
     *
     * <p>⚠️ <b>실패의 두 갈래를 섞지 않는 것이 이 메서드의 계약이다.</b>
     *
     * <ul>
     *   <li><b>빈 결과 → 다음 거래소.</b> 거래소가 틀리면 KIS는 에러가 아니라 빈 문자열·빈
     *       배열을 준다. 그건 실패가 아니라 「여기 없다」다.
     *   <li><b>예외 → 다음 거래소, 그리고 <u>마지막에 되던진다</u>.</b> {@code rt_cd=1}(초당
     *       거래건수 초과)이 이 앱키에서는 흔한 경로다 — NAS에서 스로틀에 걸렸다고 NYS를
     *       시도조차 못 하면 종목이 빈손이 된다. 전부 실패했으면 <b>원래 예외를 그대로</b>
     *       올린다: 메시지만 베끼면 타입이 사라져 브레이커가 다시 못 가른다.
     *   <li><b>{@link KisThrottle.Congested}만 곧바로 던진다.</b> 우리 간격 문이 막힌 것이라 다음 거래소도 같은 문에서
     *       대기 한도를 다시 채운다.
     * </ul>
     *
     * <p>둘이 다 「없다」로 끝나면 그것은 KIS의 장애가 아니라 <b>KIS가 모르는 심볼</b>이므로
     * {@link KisStockApi.Unsupported}다 — 같은 입력이면 영원히 같은 실패이고, HTTP 호출조차 없이 나는
     * 실패를 상대 장애로 세면 안 된다({@code application.yml}의 {@code kisStock}이 그것을
     * {@code ignoreExceptions}에 두는 이유다).
     *
     * <p>⚠️ <b>호출과 해석을 갈라 받는다.</b> {@code call}만 {@code try} 안이고 {@code read}는 밖이다.
     * 한 덩이로 받으면 <b>응답을 읽다 난 오류가 「이 거래소가 실패했다」로 잡혀</b> — KIS가 일봉 날짜를
     * {@code 20260231}로 주면 — 다음 거래소를 한 번 더 부르고(1초) 원인이 뒤엣것의 실패에 묻힌다.
     *
     * <p>{@code remember}는 값을 만든 <b>뒤에</b> 한다 — 쓸 값을 못 만든 거래소를 기억하지 않는다.
     *
     * @param what   로그·예외에 실리는 이름. 거래소마다 같은 이름으로 찍혀야 어느 조회인지 읽힌다
     * @param absent 다 훑어도 빈손일 때의 꼬리말({@code "응답에 현재가가 없습니다"})
     * @param call   {@code (거래소, what)} → 받은 응답. <b>이것만 실패가 「다음 거래소」다</b>
     * @param read   {@code (거래소, 응답)} → 값, 또는 <b>「여기 없다」면 빈 {@link Optional}</b>.
     *               여기서 난 예외는 <b>그대로 전파된다</b> — 거래소를 바꿔도 같을 일이다
     */
    private <T, R> R overExchanges(String symbol, String what, String absent,
                                   BiFunction<String, String, T> call,
                                   BiFunction<String, T, Optional<R>> read) {
        RuntimeException failure = null;
        // 기억해 둔 거래소가 있으면 그것부터 — 목록을 두 곳에 적지 않는다
        for (String exchange : exchangesToTry(symbol)) {
            T response;
            try {
                response = call.apply(exchange, what);
            } catch (KisThrottle.Congested ours) {
                // 우리 문이 막힌 것이라 거래소를 바꿔도 같다 — 대기 한도를 거래소마다 다시 채우지 않고 다음 출처로 넘긴다
                throw ours;
            } catch (RuntimeException e) {
                log.warn("[stock] {} — {} 조회 실패, 다음 거래소로 넘어갑니다: {}",
                        what, exchange, FailureReason.of(e));
                failure = e;
                continue;
            }
            Optional<R> found = read.apply(exchange, response);
            if (found.isEmpty()) {
                continue;
            }
            exchanges.remember(symbol, exchange);
            return found.get();
        }
        if (failure != null) {
            throw failure;
        }
        throw new KisStockApi.Unsupported("KIS " + what + " " + absent);
    }

    /**
     * 물어볼 거래소 순서.
     *
     * <p><b>지난번에 찾아 기억해 둔 것이 있으면 그것부터다</b> — 거기서 찾으면 탐색 비용이 없다.
     * 그 기억은 30일 간다({@link KisExchangeCache}). ⚠️ 나머지를 뒤에 남겨 두는 것은 상장을 옮긴
     * 종목 때문이다 — 기억한 곳만 물으면 빈손이 30일 굳는다. 다른 곳에서 찾으면 그쪽으로 다시 기억한다.
     *
     * <p>모르면 나스닥부터 본다. 사용자가 물을 법한 미국 종목이 그쪽에 더 많다.
     */
    private List<String> exchangesToTry(String symbol) {
        List<String> all = List.of(NASDAQ, NYSE, AMEX);
        String remembered = exchanges.of(symbol);
        if (remembered == null) {
            return all;
        }
        return Stream.concat(Stream.of(remembered), all.stream().filter(e -> !e.equals(remembered))).toList();
    }
}
