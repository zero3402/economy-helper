package io.saiden.economyhelper.weather.application;

import io.saiden.economyhelper.shared.support.Chars;
import io.saiden.economyhelper.shared.support.FailureReason;
import io.saiden.economyhelper.weather.application.port.out.Geocoder;
import io.saiden.economyhelper.weather.application.port.out.PlaceResolver;
import io.saiden.economyhelper.weather.domain.GeoLocation;
import io.saiden.economyhelper.weather.domain.ResolvedPlace;
import io.saiden.economyhelper.weather.domain.Weather;
import io.saiden.economyhelper.weather.domain.WeatherPeriod;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * {@code /weather} 한 번의 전체 경로 — <b>해석 → 지오코딩 → 조회</b>.
 *
 * <p>웹훅이 이 세 단계를 직접 엮으면 컨트롤러가 도메인 지식을 들게 된다. {@code NewsFacade}가
 * 검색어 확장·랭킹·번역을 한 자리에 묶은 것과 같은 이유로 여기에 모은다.
 *
 * <p><b>LLM이 죽어도 답이 나간다.</b> 해석에 실패하면 사용자 원문을 그대로 지오코딩에 넣는다 —
 * {@code 파리}·{@code Tokyo} 같은 평범한 지명은 그걸로 걸린다. {@code StockService}가 LLM 실패
 * 시 이름 검색으로 내려가는 것과 같은 구조다. 원문으로도 못 찾으면 「찾지 못했다」가 아니라
 * 「잠시 후 다시」다 — 그때는 해석기가 살아 있었다면 찾았을 수 있다. 원문에 날짜·기간 말이 있어도
 * 「잠시 후 다시」다({@link #saysWhen}) — 펼 해석기가 없는데 답하면 묻지 않은 날(오늘)의 값이 나간다.
 */
@Service
public class WeatherFacade {

    private static final Logger log = LoggerFactory.getLogger(WeatherFacade.class);

    /**
     * 원문에 <b>해석기 없이는 못 펴는</b> 날짜·기간 말이 있나 — 해석기가 죽었을 때만 쓴다.
     *
     * <p>날짜를 펴는 일은 해석기({@code WeatherResolver})의 몫이고 여기서 다시 하지 않는다. 이것은
     * 「펴야 할 것이 있다」만 본다 — 있으면 오늘로 답하지 않고 「잠시 후 다시」다. 그래서 넓게 잡는다:
     * 지명에 숫자가 드물어 <b>숫자는 전부</b> 날짜·일수로 보고(「8/16」·「16일」·「3일치」), 한글은 낱말로 본다.
     * 「주」 한 글자는 보지 않는다(「제주」·「광주」·「전주」). 「오늘」은 해석 없이도 오늘이라 넣지 않는다.
     * 대가: 숫자가 든 지명이나 여기 없는 말(「낼」 따위)은 각각 「잠시 후 다시」·오늘 예보가 된다 —
     * 해석기가 죽은 동안만이다.
     */
    private static final List<String> WHEN_WORDS = List.of(
            "내일", "모레", "글피", "어제", "그제", "그저께", "주말", "요일", "일주일", "주간", "보름",
            "하루", "이틀", "사흘", "나흘", "닷새", "엿새", "이레", "여드레", "아흐레", "열흘");

    /** 뒤에 (공백을 건너) 「주」가 오면 기간이다 — 「이번 주」·「다음주」. 「주」 한 글자만으로는 보지 않는다. */
    private static final List<String> WEEK_LEADS = List.of("이번", "다음", "다다음", "지난", "저번");

    /** 영어 낱말 — 낱말 전체가 같아야 한다. 복수형(weekends·mondays)도 날짜 말이다. */
    private static final Set<String> WHEN_ENGLISH = Set.of(
            "tomorrow", "yesterday", "weekend", "weekends", "week", "weeks",
            "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
            "mondays", "tuesdays", "wednesdays", "thursdays", "fridays", "saturdays", "sundays");

    private final PlaceResolver resolver;
    private final Geocoder geocoding;
    private final WeatherService weatherService;

    public WeatherFacade(PlaceResolver resolver, Geocoder geocoding,
                         WeatherService weatherService) {
        this.resolver = resolver;
        this.geocoding = geocoding;
        this.weatherService = weatherService;
    }

    /**
     * 검색 한 건.
     *
     * @return 못 찾은 이유까지 담은 결과 — 호출자가 문구를 고른다
     */
    public Lookup search(String query) {
        try {
            return lookup(query);
        } catch (RuntimeException e) {
            // geocoding.find() 등에 걸린 @Cacheable 프록시가 던지는 것을 잡는다 — Redis가 죽으면 캐시 계층이
            // 던지는데 그건 어댑터 안쪽 try가 못 잡는다(메서드 밖이다). 없으면 /weather가 무응답이 된다.
            // 해석기의 고장은 lookup이 따로 받는다 — 원문 지오코딩까지 해 본 뒤에 「잠시 후 다시」다
            log.error("[weather] '{}' 조회 실패: {}", query, FailureReason.of(e));
            return Lookup.unavailable();
        }
    }

    private Lookup lookup(String query) {
        Resolution resolution = resolve(query);
        Optional<ResolvedPlace> resolved = resolution.resolved();

        if (resolution.resolverDown() && saysWhen(query)) {
            // ⚠️ 원문 지오코딩이 지명을 찾더라도 답하지 않는다 — 「미금 내일」의 「내일」을 펼 해석기가 없어
            //    오늘 예보가 나간다. 묻지 않은 날의 값은 틀린 값이고, 틀린 값은 빈칸보다 나쁘다
            log.warn("[weather] '{}'에 날짜·기간이 있는데 해석기가 죽어 펼 수 없습니다 — 잠시 후 다시", query);
            return Lookup.unavailable();
        }

        Optional<GeoLocation> place = locate(query, resolved.orElse(null));
        if (place.isEmpty()) {
            return placeMissing(resolution);
        }
        return forecastAt(place.get(), resolved.orElse(null));
    }

    /**
     * 해석 한 번의 결과.
     *
     * @param resolved     해석기가 읽은 것. 못 읽었거나 해석기가 죽었으면 비어 있다
     * @param resolverDown 해석기가 <b>고장으로</b> 못 읽었나 — 「특정하지 못했다」와 다르다
     */
    private record Resolution(Optional<ResolvedPlace> resolved, boolean resolverDown) {}

    /** 친 그대로 해석기에 넘긴다(캐시 키는 해석기가 다듬는다 — {@code PlaceResolver}). 고장이면 그 사실을 함께 돌려준다. */
    private Resolution resolve(String query) {
        try {
            return new Resolution(resolver.resolve(query), false);
        } catch (RuntimeException e) {
            // 해석기(LlmJson.Failed)나 거기 걸린 @Cacheable 프록시가 던졌다 — 원문 지오코딩은 그래도 해 본다
            log.warn("[weather] '{}' 해석 실패 — 원문으로 찾습니다: {}", query, FailureReason.of(e));
            return new Resolution(Optional.empty(), true);
        }
    }

    /** 지점을 못 정했을 때의 답 — 「잠시 후 다시」·「지역을 적어 주세요」·「찾지 못했다」를 가른다. */
    private static Lookup placeMissing(Resolution resolution) {
        if (resolution.resolverDown()) {
            // ⚠️ 「찾지 못했다」가 아니다 — 살아 있는 해석기라면 「서현역 내일」에서 「서현역」을 떼어 물었다.
            //    못 찾음으로 답하면 사용자가 다시 묻지 않는다(실물 감사 2026-10-14, Gemini 503 중)
            return Lookup.unavailable();
        }
        // ⚠️ 둘을 반드시 가른다. '내일 서현'처럼 지역을 적었는데 못 찾은 경우까지
        // "지역을 적어 주세요"로 답하면, 이미 적은 사용자에게 적으라고 하는 꼴이 된다.
        // LLM이 지역을 못 읽었을 때만 물어본다
        Optional<ResolvedPlace> resolved = resolution.resolved();
        return resolved.isPresent() && !resolved.get().hasPlace()
                ? Lookup.noPlace()
                : Lookup.notFound();
    }

    /**
     * 정해진 지점의 예보 — 기간을 펴고, 못 펴거나 예보가 닿지 않으면 그렇게 답한다.
     *
     * @param resolved 해석기가 읽은 것. 없으면({@code null}) 오늘 하루치다
     */
    private Lookup forecastAt(GeoLocation place, ResolvedPlace resolved) {
        // 그 지역의 오늘은 한 번만 잰다 — 자정을 걸친 조회가 날짜마다 다른 「오늘」을 쓰지 않게
        WeatherService.Calendar calendar = weatherService.calendar(place);
        LocalDate today = calendar.today();

        // 날짜를 적었는데 우리가 못 폈으면 그렇게 말한다(ResolvedPlace.mentionsDate)
        if (resolved != null && resolved.mentionsDate() && dateOf(today, resolved) == null) {
            return Lookup.unreadableDate();
        }

        WeatherPeriod period = periodOf(today, resolved).endingBy(calendar.lastForecastDay());
        if (period.startsAfter(calendar.lastForecastDay())) {
            // 빈손으로 두지 않고 며칠까지 되는지 밝힌다
            return Lookup.tooFarAhead(calendar.lastForecastDay());
        }
        return weatherService.forecast(place, period, today)
                .map(weather -> Lookup.found(List.of(weather)))
                .orElseGet(Lookup::unavailable);
    }

    /**
     * 좌표를 정한다 — <b>LLM이 다듬은 지명을 먼저, 안 되면 원문으로.</b>
     *
     * <p>LLM이 지역을 못 읽었어도 포기하지 않는다. 사용자가 이미 지오코딩이 찾을 수 있는
     * 이름을 쳤을 수 있고, 그때 LLM 실패가 곧 검색 실패가 되면 아깝다.
     */
    private Optional<GeoLocation> locate(String query, ResolvedPlace resolved) {
        if (resolved != null && resolved.hasPlace()) {
            String asked = resolved.query().trim();
            Optional<GeoLocation> byResolved =
                    geocoding.find(asked, resolved.country())
                            // 로마자로 온 이름을 물어본 한국어 지명으로 바꾼다. 지오코딩이
                            // 담을 때가 아니라 여기서 하는 이유는 그 결과가 30일 캐시에
                            // 들어가기 때문이다 — GeoLocation.labelledFor javadoc 참고
                            .map(place -> place.labelledFor(asked));
            if (byResolved.isPresent()) {
                return byResolved;
            }
            log.info("[weather] LLM이 준 '{}'를 못 찾아 원문으로 다시 시도합니다", resolved.query());
        }
        // 지역이 아예 없는 물음('일주일치 날씨')도 여기까지 온다 — 그때는 빈손으로 돌려주고
        // 호출자가 "어느 지역인지 적어 주세요"로 답한다. 우리가 지역을 골라 주면
        // 그 답이 맞는지 사용자가 알 수 없다
        String asked = query.trim();
        return geocoding.find(asked, null).map(place -> place.labelledFor(asked));
    }

    /** 원문에 날짜·기간 말이 있나 — 전각을 접은 뒤에 본다({@code ８/１６}도 숫자다). */
    static boolean saysWhen(String query) {
        String folded = Normalizer.normalize(query, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return folded.chars().anyMatch(Chars::isAsciiDigit)
                || WHEN_WORDS.stream().anyMatch(folded::contains)
                || WEEK_LEADS.stream().anyMatch(lead -> followedByWeek(folded, lead))
                || englishWords(folded).anyMatch(WHEN_ENGLISH::contains);
    }

    private static boolean followedByWeek(String text, String lead) {
        for (int at = text.indexOf(lead); at >= 0; at = text.indexOf(lead, at + 1)) {
            int next = Chars.skipSpaces(text, at + lead.length());
            if (next < text.length() && text.charAt(next) == '주') {
                return true;
            }
        }
        return false;
    }

    /** ASCII 영문 낱말들 — 영문이 아닌 글자가 경계다({@code 서울weekend}의 {@code weekend}도 낱말이다). */
    private static Stream<String> englishWords(String text) {
        Stream.Builder<String> words = Stream.builder();
        int i = 0;
        while (i < text.length()) {
            int end = Chars.skipWhile(text, i, Chars::isAsciiLetter);
            if (end > i) {
                words.add(text.substring(i, end));
                i = end;
            } else {
                i++;
            }
        }
        return words.build();
    }

    /**
     * 기간을 편다. <b>기준은 그 지역의 오늘</b>이고, 해석이 없으면 오늘 하루치다.
     *
     * <p>연도를 적은 날짜가 먼저다. 없으면 월·일만 적은 것으로 보고 <b>가장 가까운 해</b>를
     * 코드가 고른다 — LLM에게 연도를 맡겼더니 {@code 8월 16일}에 2024년을 지어냈다.
     */
    private static WeatherPeriod periodOf(LocalDate today, ResolvedPlace resolved) {
        if (resolved == null) {
            return WeatherPeriod.of(today, null, null, null);
        }
        // 날짜를 적었으면 그 날이 이긴다 — 적은 날을 버리고 다른 날을 답하면 틀린 값이다.
        // 그다음이 요일(하루), 그다음이 주말(토·일)이다 — 「일요일」을 주말로 읽으면 토요일이 끼어든다
        // ⚠️ 「다음 주」는 LLM이 두 필드 중 어디에 적을지 흔들린다 — 요일에는 weekOffset, 주말에는 offsetDays 7을
        //    달라고 했지만 반대로 오면 이번 주가 나간다. 어느 쪽으로 와도 같은 주를 고른다
        if (resolved.asksWeekday() && !resolved.mentionsDate()) {
            // 그 요일부터 며칠치 — 「일요일부터 사흘」도 되고, 꼬리는 of()가 예보 상한으로 자른다
            LocalDate from = WeatherPeriod.weekday(today, resolved.weekday(), weeksAhead(resolved)).from();
            return WeatherPeriod.of(today, from, null, resolved.days());
        }
        if (resolved.asksWeekend() && !resolved.mentionsDate()) {
            Integer weeks = weeksAhead(resolved);
            // ⚠️ 두 갈래를 다 Integer로 둔다 — 한쪽이 int면 offsetDays가 언박싱돼 null에서 NPE가 난다
            Integer offset = weeks == null ? resolved.offsetDays() : Integer.valueOf(weeks * 7);
            return WeatherPeriod.weekend(today, offset);
        }
        Integer offset = resolved.offsetDays();
        Integer weeks = weeksAhead(resolved);
        if ((offset == null || offset == 0) && weeks != null) {
            // 요일 없는 「다음 주」를 weekOffset으로만 준 것이다 — 버리면 오늘이 나간다
            offset = weeks * 7;
        }
        return WeatherPeriod.of(today, dateOf(today, resolved), offset, resolved.days());
    }

    /**
     * 몇 주 뒤인가 — {@code weekOffset}이 있으면 그것, 없으면 <b>7의 배수인</b> {@code offsetDays}를 주로 읽는다
     * (「다음 주 화요일」을 {@code offsetDays: 7}로 준 경우). 둘 다 아니면 {@code null}(이번 주).
     * 음수는 지난 주다 — 「지난주 금요일」을 다가오는 금요일로 답하지 않는다. 지난 날은 재분석이 맡는다.
     */
    private static Integer weeksAhead(ResolvedPlace resolved) {
        if (resolved.weekOffset() != null && resolved.weekOffset() != 0) {
            return resolved.weekOffset();
        }
        Integer days = resolved.offsetDays();
        return days != null && days != 0 && days % 7 == 0 ? days / 7 : null;
    }

    /**
     * 사용자가 적은 날짜 — <b>적은 것은 쓰고 안 적은 것만 채운다.</b>
     *
     * <p>연도까지 적었으면 그대로, 아니면 {@link WeatherPeriod#nearestOccurrence}가 안 적은
     * 연도·월을 오늘 기준으로 고른다. 날짜를 아예 안 적었으면 {@code null}이고 호출자가
     * {@code offsetDays}로 간다.
     */
    private static LocalDate dateOf(LocalDate today, ResolvedPlace resolved) {
        if (resolved.absoluteDate() != null) {
            return resolved.absoluteDate();
        }
        return WeatherPeriod.nearestOccurrence(today, resolved.month(), resolved.day());
    }

    /**
     * 조회 결과와 <b>못 된 이유</b>.
     *
     * <p>여섯으로 가르는 이유는 사용자가 할 일이 다르기 때문이다 — 지역을 못 찾은 것은 검색어를
     * 고쳐야 하고, 너무 먼 미래는 고쳐도 안 되며, 조회 실패는 잠시 뒤 다시 치면 된다.
     *
     * @param lastForecastDay 예보가 닿는 마지막 날 — {@link Reason#TOO_FAR_AHEAD}일 때만 있다. KST 새벽에는 UTC 상한 때문에
     *                        하루 짧아지므로 문구가 고정된 날수가 아니라 이 날짜를 말한다
     */
    public record Lookup(List<Weather> places, Reason reason, LocalDate lastForecastDay) {

        public enum Reason { FOUND, NO_PLACE, NOT_FOUND, UNREADABLE_DATE, TOO_FAR_AHEAD, UNAVAILABLE }

        public Lookup(List<Weather> places, Reason reason) {
            this(places, reason, null);
        }

        /** 날짜를 적었는데 펼 수 없었다 — 조용히 오늘로 만들지 않는다. */
        static Lookup unreadableDate() {
            return new Lookup(List.of(), Reason.UNREADABLE_DATE);
        }

        static Lookup found(List<Weather> places) {
            return new Lookup(List.copyOf(places), Reason.FOUND);
        }

        /** 지역을 아예 안 적었다 — 적은 것을 못 찾은 {@link #notFound()}와 다른 답이 나가야 한다. */
        static Lookup noPlace() {
            return new Lookup(List.of(), Reason.NO_PLACE);
        }

        static Lookup notFound() {
            return new Lookup(List.of(), Reason.NOT_FOUND);
        }

        static Lookup tooFarAhead(LocalDate lastForecastDay) {
            return new Lookup(List.of(), Reason.TOO_FAR_AHEAD, lastForecastDay);
        }

        static Lookup unavailable() {
            return new Lookup(List.of(), Reason.UNAVAILABLE);
        }
    }
}
