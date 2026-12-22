package io.saiden.economyhelper.stock.adapter.out.kis;

import static io.saiden.economyhelper.shared.domain.Calendars.SEOUL;
import static io.saiden.economyhelper.shared.domain.Calendars.COMPACT_DATE;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.saiden.economyhelper.config.CacheNames;
import io.saiden.economyhelper.infrastructure.kis.KisCall;
import io.saiden.economyhelper.infrastructure.kis.KisHeaders;
import io.saiden.economyhelper.infrastructure.kis.KisResponse;
import io.saiden.economyhelper.shared.domain.Calendars;
import io.saiden.economyhelper.shared.domain.Price;
import io.saiden.economyhelper.shared.support.Fetched;
import io.saiden.economyhelper.stock.application.port.out.DomesticOutlookClient;
import io.saiden.economyhelper.stock.domain.StockOutlook.Dividend;
import io.saiden.economyhelper.stock.domain.StockOutlook;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

/**
 * 국내 종목의 <b>목표주가·배당</b> — KIS {@code invest-opinion}과 예탁원정보(배당일정) {@code ksdinfo/dividend}.
 *
 * <p><b>투자의견 응답은 컨센서스가 아니라 발표 건이다</b>(실측 2026-08-21, 삼성전자 7~8월 12행):
 *
 * <pre>
 * {"stck_bsop_date":"20260810","mbcr_name":"키움",
 *  "invt_opnn":"BUY","invt_opnn_cls_code":"2","hts_goal_prc":"350000", …}
 * </pre>
 *
 * 그래서 {@link InvestOpinions}가 증권사별 최신 한 건만 남겨 접는다. ⚠️ <b>읽는 것은 목표가뿐이다</b> — 의견
 * 등급({@code invt_opnn}·{@code invt_opnn_cls_code})은 표기도 코드도 갈려 쓰지 않는다 → ADR-0001.
 *
 * <p><b>배당은 예탁원정보(배당일정)가 준다</b> — 실측과 결정은 → ADR-0005:
 *
 * <pre>
 * {"output1":[{"record_date":"20260630","sht_cd":"005930","divi_kind":"분기",
 *              "per_sto_divi_amt":"374","divi_pay_dt":"2026/08/28", …}], "rt_cd":"0", …}
 * </pre>
 *
 * <ul>
 *   <li>⚠️ <b>날짜 모양이 한 행 안에서 갈린다</b> — {@code record_date}는 {@code yyyyMMdd}, {@code divi_pay_dt}는
 *       {@code yyyy/MM/dd}. 하나로 읽으면 한쪽이 조용히 죽는다
 *   <li>⚠️ <b>{@code F_DT}·{@code T_DT}는 지급일이 아니라 기준일을 거른다</b>({@link #DIVIDEND_LOOKBACK_DAYS})
 *   <li>⚠️ <b>배당금 {@code "0"}·지급일 {@code ""}인 행이 온다</b> — 아직 안 정해진 것이고 값이 아니다.
 *       고르는 규칙은 {@link Dividend#nextOf}가 든다
 *   <li>⚠️ 배열 이름이 {@code output1}이다 — 투자의견은 {@code output}이다. 잘못 적으면 오류 없이 빈 목록이다
 * </ul>
 *
 * <p>⚠️ <b>ETF·ETN에는 투자의견만 건너뛴다 — 배당은 묻는다.</b> 목표가는 늘 0행이지만 분배금은 같은 배당일정
 * 응답에 온다. 그래서 캐시 열쇠도 <b>코드뿐</b>이다 — {@code fund}가 달라도 결과가 같다.
 *
 * <p>⚠️ <b>하나라도 받았으면 그것으로 답하고 담는다.</b> 「하나라도 실패하면 던진다」로 좁히면 아무것도 안 담겨
 * 조회마다 시세와 공유하는 KIS 간격 문을 2초씩 다시 쓴다. 다시 될 수도 있는 실패만 예외다({@link #rethrowIfFailedForNow}).
 *
 * <p>⚠️ <b>실패를 삼키지 않는다 — 던진다.</b> 삼키면 {@code @CircuitBreaker}가 성공으로 세어 영원히 안 열린다.
 * <b>삼키는 일은 {@code StockService}가</b> 브레이커가 실패를 본 뒤에 한다.
 *
 * <p>빈 값은 <b>값</b>이다 — 그 종목에 의견을 낸 증권사가 없고 잡힌 배당이 없다는 뜻이고, 그건 실패가 아니다.
 */
@Component
public class KisDomesticOutlookClient implements DomesticOutlookClient {

    private static final Logger log = LoggerFactory.getLogger(KisDomesticOutlookClient.class);

    private static final String OPINION_PATH = "/uapi/domestic-stock/v1/quotations/invest-opinion";
    private static final String OPINION_TR_ID = "FHKST663300C0";

    /** 화면 구분 코드. 투자의견 엔드포인트가 요구하는 고정값이다. */
    private static final String SCREEN_DIV = "16633";

    private static final String DIVIDEND_PATH = "/uapi/domestic-stock/v1/ksdinfo/dividend";
    private static final String DIVIDEND_TR_ID = "HHKDB669102C0";

    /**
     * 투자의견을 며칠치 물을지.
     *
     * <p>증권사는 분기 실적 즈음에 몰아서 내므로 한 달로는 의견이 없는 종목이 흔하다.
     * 실측(2026-08-21)으로 삼성전자가 7~8월 두 달에 12행이었다. 넉넉히 잡아도 응답이
     * 수십 행이라 비용이 같고, 접는 쪽에서 증권사별 최신 하나만 남기므로 오래된 것이
     * 화면에 새지 않는다.
     */
    private static final int OPINION_LOOKBACK_DAYS = 180;

    /**
     * 배당을 며칠치 <b>되짚을지</b> — <b>연 1회 주기(365)를 넘어야 한다.</b>
     *
     * <p><b>예탁원은 다음 기준일을 미리 올리지 않으므로</b> 쓸 수 있는 것은 사실상 이미 지난 마지막 기준일이다. 그것이
     * 창 밖으로 나가면 0행이 되어, 180일이면 <b>연 1회 결산배당</b> 종목이 반년 가까이 빈칸이다 → ADR-0005.
     * ⚠️ 분기배당 표본(삼성전자·SK하이닉스)으로는 이것이 안 보인다.
     *
     * <p>옛 배당이 화면에 새지 않는다 — {@link Dividend#nextOf}가 앞으로 올 것이 없을 때 가장 최근 한 건만 고른다.
     */
    private static final int DIVIDEND_LOOKBACK_DAYS = 400;

    /** 배당 기준일을 앞으로 며칠까지 볼지 — 기준일은 두어 주 전에 잡히므로 넉넉하다. */
    private static final int DIVIDEND_LOOKAHEAD_DAYS = 180;

    /**
     * {@code divi_pay_dt}의 모양 — <b>한 행 안에서 {@code record_date}({@code Calendars.COMPACT_DATE})와 다르다.</b>
     *
     * <p>⚠️ <b>{@code uuuu}와 STRICT</b>(docs/design.md 4.8) — SMART면 {@code 2026/02/31}이
     * 조용히 2026-02-28이 되고, 같은 행의 {@code record_date}(STRICT)와 판정이 갈린다.
     */
    private static final DateTimeFormatter SLASHED = DateTimeFormatter
            .ofPattern("uuuu/MM/dd").withResolverStyle(ResolverStyle.STRICT);

    private final KisCall kis;
    private final Clock clock;

    public KisDomesticOutlookClient(KisCall kis, Clock clock) {
        this.kis = kis;
        this.clock = clock;
    }

    /**
     * @param code 6자리 종목코드
     * @param fund 색인이 ETF·ETN이라고 알려 줬나 — 참이면 투자의견을 <b>안 묻고</b> 배당만 묻는다
     * @return 접은 전망. 의견을 낸 증권사도 잡힌 배당도 없으면 빈 값 — 그건 값이고 실패가 아니다
     * @throws RuntimeException <b>성공한 조회가 하나도 없을 때</b> 던진다 — 원래 예외를 그대로 올린다.
     *                          삼키는 것은 {@code StockService}이고, 그래야 브레이커가 실패를 먼저 센다
     */
    @Override
    // ⚠️ Optional을 돌려주지 않는다 — 빈 Optional은 스프링이 null로 벗겨 캐시에 못 담고(unless 없이는
    //    IllegalArgumentException, 실물 감사 2026-08-28) 전망 없는 종목마다 KIS 1초를 다시 쓴다.
    //    빈 값 **객체**를 돌려 그것도 12시간 담는다
    @Cacheable(cacheNames = CacheNames.KIS_OUTLOOK, key = "#code", unless = "#result == null")
    @CircuitBreaker(name = "kisOutlook")
    public StockOutlook outlook(String code, boolean fund) {
        // 겹치지 않는다 — KIS 간격은 호출 **시작** 사이 1초라 겹쳐도 둘째는 1초를 기다린다. 순서대로 부르는 것과 같다
        Fetched<Price> target = fund ? Fetched.skipped() : Fetched.attempt(() -> targetOf(code));
        Fetched<Dividend> dividend = Fetched.attempt(() -> dividendOf(code));
        // ⚠️ **성공한 것이 하나도 없을 때만 던진다** — 「안 물었다」는 성공으로 세지 않는다.
        //    ETF는 목표가를 안 묻는데 그것을 성공으로 세면 배당 실패가 가려져 정상 반환이 되고,
        //    그 순간 위의 @CircuitBreaker가 실패를 못 본다.
        //    반대로 하나라도 받았으면 담는다 — 안 담으면 조회마다 KIS 문 2초를 다시 쓴다
        if (!target.succeeded() && !dividend.succeeded()) {
            rethrowFirstFailure(target, dividend);
        }
        // ⚠️ 한쪽이 **잠시의 실패**(우리 문 혼잡·KIS 초당 한도)로 빠졌으면 반쪽을 담지 않고 던진다 — 담으면 그 칸이
        //    12시간 「없음」으로 굳는다. 브리핑이 KIS 호출을 몰아 문 대기 20초를 넘기면 그날 목표가 줄이 통째로 사라졌다.
        //    전망은 보충이라 이번 답에서 그 줄들만 빠진다
        rethrowIfFailedForNow(target);
        rethrowIfFailedForNow(dividend);
        // 비어도 돌려준다 — 값이라 캐시된다(ETF·ETN이 늘 그렇다).
        // 실적발표일은 어느 엔드포인트도 주지 않는다. 국내에 무료 출처가 없어 null로 남고, 화면은 그 줄을 안 적는다
        return new StockOutlook(null, target.value(), dividend.value());
    }

    /** 증권사별 최신 발표를 접은 평균 목표가 — 발표한 곳이 없으면 {@code null}. */
    private Price targetOf(String code) {
        Opinions response = kis.get(Opinions.class, OPINION_TR_ID, code + " 투자의견", uriBuilder -> uriBuilder
                .path(OPINION_PATH)
                .queryParam("FID_COND_MRKT_DIV_CODE", KisStockApi.KRX_STOCK)
                .queryParam("FID_COND_SCR_DIV_CODE", SCREEN_DIV)
                .queryParam("FID_INPUT_ISCD", code)
                .queryParam("FID_INPUT_DATE_1", KisHeaders.daysAgo(clock, OPINION_LOOKBACK_DAYS))
                .queryParam("FID_INPUT_DATE_2", KisHeaders.today(clock))
                .build());
        return InvestOpinions.averageTargetOf(rowsOf(response)).flatMap(Price::of).orElse(null);
    }

    /** 다음 배당 — 잡힌 것이 없으면 {@code null}. 고르는 규칙은 {@link Dividend#nextOf}. */
    private Dividend dividendOf(String code) {
        LocalDate today = LocalDate.now(clock.withZone(SEOUL));
        Dividends response = kis.get(Dividends.class, DIVIDEND_TR_ID, code + " 배당일정", uriBuilder -> uriBuilder
                .path(DIVIDEND_PATH)
                .queryParam("CTS", "")
                .queryParam("GB1", "0")   // 배당 전체 — 결산·중간을 가르지 않는다
                .queryParam("F_DT", today.minusDays(DIVIDEND_LOOKBACK_DAYS)
                        .format(Calendars.COMPACT_DATE))
                .queryParam("T_DT", today.plusDays(DIVIDEND_LOOKAHEAD_DAYS)
                        .format(Calendars.COMPACT_DATE))
                .queryParam("SHT_CD", code)
                .queryParam("HIGH_GB", "")
                .build());
        return Dividend.nextOf(dividendRowsOf(response), today);
    }

    /** 다시 될 수도 있는 실패(초당 한도 등)면 던진다 — 반쪽 전망을 12시간 담지 않는다. */
    private static void rethrowIfFailedForNow(Fetched<?> call) {
        if (call.failure() != null && KisHeaders.failedForNow(call.failure())) {
            throw call.failure();
        }
    }

    /**
     * 실패한 다리의 <b>예외를 그대로</b> 올린다 — 감싸지 않는다.
     *
     * <p>감싸면 타입이 사라져 브레이커의 {@code ignoreExceptions}가 안 맞고 원인 사슬도 끊긴다
     * ({@code KisThrottle.Congested}가 그 목록에 있는 이유가 「우리 문이 우리를 거절한 것을 상대
     * 장애로 세지 않는다」인데, 맨 {@code IllegalStateException}으로 바꿔 던지면 그 보호에서 빠진다).
     * 둘이 다 실패했으면 첫째를 던지고 둘째를 {@code addSuppressed}로 붙인다 — 로그에 둘 다 남는다.
     *
     * <p>부를 자리에서 「성공한 것이 하나도 없다」를 이미 확인하므로 실패가 적어도 하나는 있다.
     */
    private static void rethrowFirstFailure(Fetched<?>... calls) {
        RuntimeException first = null;
        for (Fetched<?> call : calls) {
            RuntimeException failure = call.failure();
            if (failure == null || failure == first) {
                // ⚠️ 같은 인스턴스를 두 번 담으면 addSuppressed가 IllegalArgumentException을 던진다.
                //    지금은 던지는 자리마다 새로 할당해 안 일어나지만, 가변인자라 (x, x)를 부르기 쉽다
                continue;
            }
            if (first == null) {
                first = failure;
            } else {
                first.addSuppressed(failure);
            }
        }
        if (first != null) {
            throw first;
        }
    }

    private static List<InvestOpinions.Opinion> rowsOf(Opinions response) {
        if (response.output() == null) {
            return List.of();
        }
        return response.output().stream()
                .filter(Objects::nonNull)
                .map(row -> new InvestOpinions.Opinion(
                        row.broker(), row.date(), row.targetPrice()))
                .toList();
    }

    private static List<Dividend> dividendRowsOf(Dividends response) {
        if (response.output1() == null) {
            return List.of();
        }
        return response.output1().stream()
                .filter(Objects::nonNull)
                .map(row -> Dividend.row(
                        date(row.recordDate(), COMPACT_DATE, "record_date"),
                        date(row.payDate(), SLASHED, "divi_pay_dt"),
                        number(row.amount())))
                .toList();
    }

    /**
     * 한 칸을 날짜로 — 공백은 「아직 없다」이고, <b>모양이 어긋나면 그 칸만 {@code null}</b>이다.
     *
     * <p>⚠️ <b>던지지 않는다.</b> 같은 입력이면 <b>영원히 같은 실패</b>인데 예외는 캐시되지 않아
     * 조회마다 되풀이되고, 캐시가 브레이커 <b>밖</b>이라 매번 세어져 브레이커를 연다 — 국내 시세가
     * 전일 종가로 강등되고 미국 시세가 빈손이 된다. {@code nextOf}가 버릴 <b>지난 행</b> 하나가 깨져도
     * 답 전체가 죽는다. 대신 <b>그 칸만 비우고 WARN에 필드 이름과 원문을 남긴다</b> — 예외 이름보다
     * 단서가 많다.
     */
    private static LocalDate date(String raw, DateTimeFormatter format, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim(), format);
        } catch (DateTimeParseException e) {
            log.warn("[kis] 배당일정의 {}를 못 읽었습니다 — 그 줄만 빠집니다: '{}'", field, raw);
            return null;
        }
    }

    /** 배당금 한 칸 — 어긋나면 그 줄만 빠진다({@link #date}와 같은 이유). */
    private static BigDecimal number(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException e) {
            log.warn("[kis] 배당일정의 per_sto_divi_amt를 못 읽었습니다 — 그 줄만 빠집니다: '{}'", raw);
            return null;
        }
    }

    /**
     * ⚠️ 배열 이름이 {@code output}이다 — 시세 경로들의 {@code output1}·{@code output2}가 아니다
     * (실측 2026-08-21: 최상위 키가 {@code rt_cd}·{@code msg_cd}·{@code msg1}·{@code output}).
     * 이름을 잘못 적으면 {@code @JsonIgnoreProperties} 때문에 <b>오류 없이 빈 목록</b>이 되어
     * 「의견을 낸 증권사가 없다」와 구분되지 않는다.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Opinions(@JsonProperty("rt_cd") String resultCode,
                    @JsonProperty("msg1") String message,

                    @JsonProperty("msg_cd") String messageCode,
                    List<Row> output) implements KisResponse {
    }

    /**
     * 발표 한 건.
     *
     * @param date        {@code stck_bsop_date} — 발표일 {@code yyyyMMdd}
     * @param broker      {@code mbcr_name} — 증권사. 같은 곳의 옛 발표를 걷어내는 키다
     * @param targetPrice {@code hts_goal_prc} — 목표가. {@code 0}일 수 있고 그건 값이 아니다
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Row(@JsonProperty("stck_bsop_date") String date,
               @JsonProperty("mbcr_name") String broker,
               @JsonProperty("hts_goal_prc") BigDecimal targetPrice) {
    }

    /** 배당일정 응답 — 배열 이름이 {@code output1}이다(실측 2026-09-07). 투자의견의 {@code output}과 다르다. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Dividends(@JsonProperty("rt_cd") String resultCode,
                     @JsonProperty("msg1") String message,

                     @JsonProperty("msg_cd") String messageCode,
                     List<DividendRow> output1) implements KisResponse {
    }

    /**
     * 배당 한 건 — 화면이 쓰는 셋만 담는다. 셋 다 <b>문자열</b>로 온다.
     *
     * @param recordDate {@code record_date} — 기준일 {@code yyyyMMdd}
     * @param payDate    {@code divi_pay_dt} — 지급일 {@code yyyy/MM/dd}. 아직 안 정해졌으면 {@code ""}
     * @param amount     {@code per_sto_divi_amt} — 주당 배당금(원). 아직 안 정해졌으면 {@code "0"}
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record DividendRow(@JsonProperty("record_date") String recordDate,
                       @JsonProperty("divi_pay_dt") String payDate,
                       @JsonProperty("per_sto_divi_amt") String amount) {
    }
}
