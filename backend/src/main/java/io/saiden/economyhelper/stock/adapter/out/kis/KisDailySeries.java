package io.saiden.economyhelper.stock.adapter.out.kis;

import io.saiden.economyhelper.config.CacheNames;
import io.saiden.economyhelper.infrastructure.kis.KisChartPrice;
import io.saiden.economyhelper.infrastructure.kis.KisHeaders;
import io.saiden.economyhelper.shared.domain.DailyBar;
import io.saiden.economyhelper.shared.domain.DailySeries;
import io.saiden.economyhelper.shared.support.FailureReason;
import io.saiden.economyhelper.stock.adapter.out.kis.KisStockResponses.Bar;
import io.saiden.economyhelper.stock.adapter.out.kis.KisStockResponses.DailyChart;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/**
 * KIS 응답의 일별 행({@code output2}) → 일봉, 그리고 <b>시세 호출이 받은 일봉으로 차트 캐시를 미리 채우기</b>.
 *
 * <p>빈이 아니다 — {@link KisStockApi}가 만들어 든다. 캐시 키는 {@link KisStockApi}의 차트 조회
 * {@code @Cacheable} 키와 <b>글자까지 같아야</b> 한다(부르는 쪽이 키를 만든다).
 */
final class KisDailySeries {

    /** 로그는 나누기 전처럼 {@link KisStockApi} 이름으로 남긴다. */
    private static final Logger log = LoggerFactory.getLogger(KisStockApi.class);

    /** 시세 응답의 일별 행({@code output2})을 차트 칸으로 옮기는 데만 쓴다 — {@link #seedSeries}. */
    private static final ObjectReader BAR_ROWS = new ObjectMapper().readerForListOf(Bar.class);

    /** 시세 응답의 일별 행으로 차트 캐시를 미리 채운다({@link #seedSeries}). {@code null}이면 안 채운다. */
    private final CacheManager caches;

    KisDailySeries(CacheManager caches) {
        this.caches = caches;
    }

    /**
     * 시세 응답의 일별 행을 차트 캐시({@link CacheNames#STOCK_SERIES})에 넣는다 — 키는 차트 조회
     * ({@link KisStockApi#dailyBars}·{@link KisStockApi#dailyBarsOfIndex})의 {@code @Cacheable} 키와 <b>글자까지 같아야</b> 한다.
     * 빈 행은 넣지 않고(그 캐시의 {@code unless}와 같다), 캐시 실패는 삼킨다 — 차트는 보충이다.
     */
    void seedSeries(String key, JsonNode rows) {
        if (caches == null || rows == null || !rows.isArray()) {
            return;
        }
        // ⚠️ 변환부터 전부 여기 안에서 한다 — 행 하나(잘못된 날짜·숫자 아닌 종가)가 시세까지 던지면
        //    폴백이 돌고 kisStock 브레이커에 실패가 쌓인다. 시세는 output2를 몰라도 나가야 한다
        try {
            List<Bar> parsed = BAR_ROWS.readValue(rows);
            seedBars(key, barsOf(parsed));
        } catch (RuntimeException e) {
            log.warn("[kis] {} 차트 캐시를 못 채웠습니다 — 차트 조회가 따로 부릅니다: {}", key, FailureReason.of(e));
        }
    }

    /**
     * 해외지수 시세의 {@code output2} — 환율과 같은 스키마라 이미 레코드로 읽혀 있어 변환만 한다({@link #toBars}).
     * 종가는 글자로 와 있고({@code KisChartPrice.Bar}) 못 읽는 행은 그 행만 빠지므로 시세가 여기서 던질 일은 없다.
     */
    void seedSeries(String key, KisChartPrice response) {
        if (response.bars() != null) {
            seedBars(key, toBars(response.bars(), KisChartPrice.Bar::on, KisChartPrice.Bar::closeOrNull, day -> true));
        }
    }

    /** 이미 받은 일봉을 차트 캐시에 넣는다 — 미국 종목은 종가일을 알려고 받은 그 일봉이다. 캐시 실패는 삼킨다. */
    void seedBars(String key, List<DailyBar> bars) {
        if (caches == null || bars.isEmpty()) {
            return;
        }
        try {
            Cache cache = caches.getCache(CacheNames.STOCK_SERIES);
            if (cache != null) {
                cache.put(key, bars);
            }
        } catch (RuntimeException e) {
            log.warn("[kis] {} 차트 캐시를 못 채웠습니다 — 차트 조회가 따로 부릅니다: {}", key, FailureReason.of(e));
        }
    }

    /** 차트 캐시에 이미 있는 일봉 — 없거나 캐시를 못 읽으면 {@code null}(캐시는 보충이다). */
    @SuppressWarnings("unchecked")
    List<DailyBar> cached(String key) {
        if (caches == null) {
            return null;
        }
        try {
            Cache cache = caches.getCache(CacheNames.STOCK_SERIES);
            Cache.ValueWrapper hit = cache == null ? null : cache.get(key);
            return hit == null ? null : (List<DailyBar>) hit.get();
        } catch (RuntimeException e) {
            log.warn("[kis] {} 차트 캐시를 못 읽었습니다 — 일봉을 다시 묻습니다: {}", key, FailureReason.of(e));
            return null;
        }
    }

    /** {@code output2}를 일봉으로 — 걸러내기와 정렬은 {@code DailySeries}가 한 곳에서 한다. */
    static List<DailyBar> barsOf(DailyChart response) {
        return barsOf(response, day -> true);
    }

    /** {@code keep}이 참인 날만 담는다 — 열넷으로 자르기 <b>전에</b> 걸러야 뺀 만큼 차트가 짧아지지 않는다. */
    static List<DailyBar> barsOf(DailyChart response, Predicate<LocalDate> keep) {
        return response == null || response.bars() == null ? List.of()
                : toBars(response.bars(), Bar::on, Bar::close, keep);
    }

    static List<DailyBar> barsOf(List<Bar> rows) {
        return rows == null ? List.of() : toBars(rows, Bar::on, Bar::close, day -> true);
    }

    /** 일별 행을 일봉으로 — 국내·미국 종목({@link Bar})과 해외지수({@link KisChartPrice.Bar})가 칸 이름만 다르다. */
    private static <T> List<DailyBar> toBars(List<T> rows, Function<T, String> date, Function<T, BigDecimal> close,
                                             Predicate<LocalDate> keep) {
        List<DailyBar> bars = new ArrayList<>();
        for (T row : rows) {
            // ⚠️ 날짜를 못 읽는 행은 그 행만 뺀다 — 빈 날짜 하나가 던지면 차트가 통째로 빠진다
            LocalDate on = row == null ? null : KisHeaders.dateOf(date.apply(row));
            BigDecimal closing = on == null || !keep.test(on) ? null : close.apply(row);
            if (closing == null) {
                continue;
            }
            bars.add(new DailyBar(on, closing));
        }
        return DailySeries.recent(bars, DailySeries.WINDOW);
    }

    /**
     * {@code output2}에서 가장 최근 거래일 — 현재가가 <b>어느 날의 값인지</b>는 여기서만 안다.
     *
     * @return 못 읽으면 {@code null}(모름). 시세는 이것 때문에 던지지 않는다
     */
    static LocalDate latestDateOf(JsonNode rows) {
        if (rows == null || !rows.isArray()) {
            return null;
        }
        try {
            List<Bar> parsed = BAR_ROWS.readValue(rows);
            return KisHeaders.latestOf(parsed.stream().filter(Objects::nonNull).map(Bar::on));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
