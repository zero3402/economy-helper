package io.saiden.economyhelper.stock.adapter.out.kis;

import static io.saiden.economyhelper.shared.domain.Calendars.SEOUL;

import io.saiden.economyhelper.config.EconomyHelperProperties.Index;
import io.saiden.economyhelper.infrastructure.kis.KisCall;
import io.saiden.economyhelper.shared.domain.DailyBar;
import io.saiden.economyhelper.shared.domain.PercentChange;
import io.saiden.economyhelper.shared.domain.Price;
import io.saiden.economyhelper.stock.adapter.out.kis.KisQuoteSupport.Basis;
import io.saiden.economyhelper.stock.adapter.out.kis.KisStockResponses.Bar;
import io.saiden.economyhelper.stock.adapter.out.kis.KisStockResponses.DailyChart;
import io.saiden.economyhelper.stock.adapter.out.kis.KisStockResponses.DomesticIndex;
import io.saiden.economyhelper.stock.adapter.out.kis.KisStockResponses.DomesticStock;
import io.saiden.economyhelper.stock.domain.StockQuote;
import io.saiden.economyhelper.stock.domain.StockSource;
import java.util.List;
import java.util.Map;

/**
 * 국내 종목·지수의 시세와 일봉 — {@link KisStockApi}의 국내 쪽 본문이다.
 *
 * <p>빈이 아니다. 캐시·브레이커는 {@link KisStockApi}의 공개 메서드에 붙어 있고, 이 클래스는
 * 그 안에서 불린다 — 프록시 경계는 그대로다.
 */
final class KisDomesticQuotes {

    private static final String STOCK_PATH =
            "/uapi/domestic-stock/v1/quotations/inquire-daily-itemchartprice";
    private static final String INDEX_PATH =
            "/uapi/domestic-stock/v1/quotations/inquire-daily-indexchartprice";

    private static final String STOCK_TR = "FHKST03010100";
    private static final String INDEX_TR = "FHKUP03500100";

    /**
     * 국내 {@code FID_ORG_ADJ_PRC} — <b>{@code 0}이 수정주가</b>(액면분할·유무상증자 반영, {@code 1}이 원주가).
     * 미국 {@code MODP}와 뜻이 반대라 상수를 나눈다(ADR-0007). 화면은 「지금 얼마냐」라 분할 전 가격이 섞이면 안 된다.
     */
    private static final String DOMESTIC_ADJUSTED = "0";

    /** 시장 구분 {@code U} — 국내 업종(주식은 {@link KisStockApi#KRX_STOCK}). */
    private static final String KRX_INDEX = "U";

    private final KisCall kis;
    private final KisQuoteSupport support;
    private final KisDailySeries series;
    private final Map<String, Index> indices;

    /** @param indices 설정 표({@code digest.indices}) — 이름 → 업종코드 */
    KisDomesticQuotes(KisCall kis, KisQuoteSupport support, KisDailySeries series, Map<String, Index> indices) {
        this.kis = kis;
        this.support = support;
        this.series = series;
        this.indices = indices;
    }

    boolean knowsIndex(String name) {
        return name != null && indices.containsKey(name);
    }

    List<DailyBar> dailyBars(String code) {
        DailyChart response = kis.get(DailyChart.class, STOCK_TR, "국내 종목 일봉 " + code,
                uri -> support.chartWindow(uri, STOCK_PATH, KisStockApi.KRX_STOCK, code)
                        .queryParam("FID_ORG_ADJ_PRC", DOMESTIC_ADJUSTED)
                        .build());
        return KisDailySeries.barsOf(response);
    }

    List<DailyBar> dailyBarsOfIndex(String name) {
        Index target = indices.get(name);
        if (target == null || !target.hasCode()) {
            // KIS에는 지수명 검색이 없다 — 코드가 없으면 만들 수 있는 요청이 아예 없다
            throw new KisStockApi.Unsupported("KIS 지수 일봉에 업종코드가 없습니다: " + name);
        }
        DailyChart response = kis.get(DailyChart.class, INDEX_TR,
                "국내 지수 일봉 " + name,
                uri -> support.chartWindow(uri, INDEX_PATH, KRX_INDEX, target.code()).build());
        return KisDailySeries.barsOf(response);
    }

    StockQuote stock(String code) {
        // 차트 창으로 부른다 — output1(현재가)은 창과 무관하고, output2가 그대로 차트가 된다
        DomesticStock response = kis.get(DomesticStock.class, STOCK_TR, "국내 종목 " + code,
                uri -> support.chartWindow(uri, STOCK_PATH, KisStockApi.KRX_STOCK, code)
                        .queryParam("FID_ORG_ADJ_PRC", DOMESTIC_ADJUSTED)
                        .build());
        DomesticStock.Quote quote = response.output();

        Price price = KisQuoteSupport.require(quote == null ? null : quote.price(), "국내 종목 " + code);
        List<Bar> rows = KisDailySeries.rowsOf(response.bars(), "국내 종목 " + code);
        series.seedSeries("stock:" + code, rows);
        Basis basis = support.basisOf(KisDailySeries.latestDateOf(rows), SEOUL);
        // 이름은 응답이 준다 — 국내 종목은 KIS가 한글명을 제대로 준다(실측: '삼성전자')
        return new StockQuote(quote.name(), price, PercentChange.ofNullable(quote.changePercent()),
                StockQuote.Money.KRW, StockQuote.Market.DOMESTIC, StockSource.KIS,
                basis.at(), basis.live());
    }

    StockQuote index(Index index) {
        Index target = known(index);
        if (!target.hasCode()) {
            // KIS에는 지수명 검색이 없다. 코드가 없으면 만들 수 있는 요청이 아예 없다
            throw new KisStockApi.Unsupported("KIS 지수 조회에 업종코드가 없습니다: " + index.name());
        }
        DomesticIndex response = kis.get(DomesticIndex.class, INDEX_TR,
                "국내 지수 " + target.name(),
                uri -> support.chartWindow(uri, INDEX_PATH, KRX_INDEX, target.code()).build());
        DomesticIndex.Quote quote = response.output();

        Price price = KisQuoteSupport.require(quote == null ? null : quote.price(), "국내 지수 " + target.name());
        List<Bar> rows = KisDailySeries.rowsOf(response.bars(), "국내 지수 " + target.name());
        series.seedSeries("index:" + target.name(), rows);
        Basis basis = support.basisOf(KisDailySeries.latestDateOf(rows), SEOUL);
        // 응답의 hts_kor_isnm은 코스피가 '종합', 코스닥이 'KOSDAQ'이다(실측) — 설정 이름을 쓴다
        return new StockQuote(target.name(), price, PercentChange.ofNullable(quote.changePercent()),
                StockQuote.Money.NONE, StockQuote.Market.DOMESTIC, StockSource.KIS,
                basis.at(), basis.live());
    }

    private Index known(Index index) {
        if (index.name() == null) {
            // 불변 맵은 null 키에 NPE를 던진다 — 그건 브레이커에 「우리 잘못」이 아닌 실패로 쌓인다
            throw new KisStockApi.Unsupported("KIS 지수 조회에 이름이 없습니다");
        }
        Index configured = indices.get(index.name());
        return configured == null || index.hasCode() ? index : configured;
    }
}
