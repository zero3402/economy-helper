package io.saiden.economyhelper.weather.adapter.out.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.saiden.economyhelper.config.CacheNames;
import io.saiden.economyhelper.infrastructure.llm.GeminiApi;
import io.saiden.economyhelper.infrastructure.llm.LlmJson;
import io.saiden.economyhelper.shared.support.Chars;
import io.saiden.economyhelper.weather.application.port.out.PlaceResolver;
import io.saiden.economyhelper.weather.domain.ResolvedPlace;
import io.saiden.economyhelper.weather.domain.WeatherPeriod;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * 사용자가 친 말에서 <b>지명과 기간</b>을 함께 뽑아낸다.
 *
 * <p>{@code 내일 서현 날씨}·{@code 2025년 8월 19일 서현 날씨}·{@code 일주일치 날씨}가 전부 같은
 * 문제다 — 군더더기를 걷어내고 무엇을 묻는지 판단하는 일이라 지명과 기간을 갈라 둘 이유가 없다.
 * {@code StockResolver}와 같은 뼈대다.
 *
 * <p><b>여기서 확정하지 않는다.</b> LLM이 준 지명을 지오코더({@code GeocodingApi})가 실제로 찾고, 없으면
 * 없는 것이다 — 환각이 구조적으로 걸러진다. <b>좌표를 지어내게 두지 않는 것</b>이 요점이다.
 *
 * <p>이 보정이 필요한 근거가 있다. 지오코딩에 {@code 서현}을 그대로 넣으면 <b>김포시 서현</b>
 * (37.646, 126.605)이 1순위로 나온다 — 분당 서현역이 아니다. LLM이 {@code 성남시}로 옮겨 주면
 * (⚠️ 「시」까지 붙여야 한다. {@code 성남}만으로는 전라북도 남원시의 마을을 집는다)
 * 옳은 좌표로 간다.
 *
 * <p>⚠️ <b>상대 표현을 날짜로 굳히지 않는다.</b> LLM에게 {@code 내일}을 계산시켜 받으면 그 값이
 * 캐시에 7일간 남아 <b>내일이 영영 그 날짜가 된다.</b> 상대는 {@code offsetDays}로 받고 날짜
 * 계산은 {@link WeatherPeriod}가 그날 한다. 절대 날짜는 애초에 낡지 않으므로 그대로 캐시한다 —
 * 이 구분 덕분에 캐시 키가 검색어 하나면 충분하다.
 *
 * <p><b>비용은 캐시가 막는다.</b> 오전 8시 알람은 좌표가 설정에 박혀 있어 이 경로를 아예 타지
 * 않는다 — LLM은 사용자가 직접 칠 때만 불리고 같은 검색어는 7일간 한 번뿐이다.
 */
@Component
public class WeatherResolver implements PlaceResolver {

    private static final Logger log = LoggerFactory.getLogger(WeatherResolver.class);

    /** 하루~열흘의 고유어 — 자리가 곧 일수다. */
    private static final List<String> NATIVE_DAYS =
            List.of("하루", "이틀", "사흘", "나흘", "닷새", "엿새", "이레", "여드레", "아흐레", "열흘");

    /** 띄어 쓴 「뒤·후」에 붙어도 며칠 뒤로 읽는 말 — 그 밖의 글자가 이어지면 지명이다({@link #endsWord}). */
    private static final List<String> LATER_TAILS =
            List.of("에", "엔", "는", "도", "의", "인", "로", "면", "부터", "쯤", "정도", "날씨");

    /** 「N일 뒤」의 N은 두 자리까지다 — {@code 123일 뒤}는 날수가 아니다. */
    private static final int MAX_DAY_DIGITS = 2;

    private static final String PROMPT = """
            사용자가 날씨를 묻고 있습니다. 아래 입력에서 **어느 지역**의 **언제** 날씨인지 판단하세요.

            규칙:
            - query: 지오코딩(지명 검색)이 찾을 수 있는 **도시 이름**으로 옮기세요.
              · **국내는 정식 행정명으로 적으세요 — 「시」·「군」·「구」까지 붙입니다.**
                예) 서울 → 서울특별시, 강남역 → 서울특별시, 분당 서현역 → 성남시,
                    부산 → 부산광역시, 제주 → 제주시, 대전 → 대전광역시
                (짧은 이름은 엉뚱한 시골 마을이 걸립니다. 반드시 행정명으로 적으세요.)
              · 역·건물·동네 이름은 그것이 속한 시·군·구로 바꾸세요.
              · **해외는 한국어 통용명을 그대로 두세요.** 예) 파리, 도쿄, 뉴욕, 런던, 상하이
                한국어 표기가 흔치 않은 도시만 현지 표기·영문으로 적되,
                **도시 이름을 끝까지 적으세요** — New York이 아니라 New York City입니다.
              · 지역을 안 적었으면 null로 두세요. 추측해서 지어내지 마세요.
            - country: 그 지역이 속한 나라의 ISO 3166-1 alpha-2 코드. 예) 한국 → KR, 프랑스 → FR
              확실하지 않으면 null로 두세요.
            - **날짜를 직접 계산하지 마세요. 연도를 절대 추측하지 마세요.**
              오늘이 몇 년 며칠인지 모른다고 가정하세요.
              · "내일" → offsetDays: 1 · "모레" → 2 · "어제" → -1 · 안 적었으면 0
              · date는 사용자가 **연도까지 직접 적었을 때만** "YYYY-MM-DD"로 채우세요.
                예) "2025년 8월 19일" → date: "2025-08-19", month: null, day: null
              · **연도 없이 월·일만 적었으면 date를 null로 두고 month·day에 숫자만 넣으세요.**
                예) "8월 16일 날씨" → date: null, month: 8, day: 16
              · **일자만 적었으면 month도 null로 두고 day만 넣으세요. 월도 추측하지 마세요.**
                예) "16일 날씨" → date: null, month: null, day: 16
                (안 적은 연도·월은 코드가 오늘 기준으로 가장 가까운 것을 고릅니다)
            - days: 며칠치인지 숫자로. 안 적었으면 1입니다.
              · "일주일치" → 7 · "3일치" → 3 · "열흘치" → 10 · "이번 주" → 7
            - weekend: **"주말"·"이번 주말"이면 true**로 두고 days·offsetDays는 비워 두세요.
              요일은 코드가 셉니다. "다음 주말" → weekend: true, offsetDays: 7. 그 밖에는 null.
            - weekday: **요일을 적었으면** 1(월)·2(화)·3(수)·4(목)·5(금)·6(토)·7(일). 날짜로 바꾸지 마세요.
              요일을 적었으면 weekend는 null입니다(「일요일」은 주말이 아니라 그날 하루입니다).
              · "일요일" → weekday: 7 · "이번 주 금요일" → weekday: 5
              · "다음 주 월요일" → weekday: 1, weekOffset: 1 · 요일이 없으면 둘 다 null
            - "날씨", "알려줘", "어때" 같은 군더더기는 무시하세요.
            - 다른 말 없이 JSON만:
              {"query": "성남시", "country": "KR", "date": null, "month": null, "day": null, "offsetDays": 1, "days": 1, "weekend": null, "weekday": null, "weekOffset": null}

            입력: %s
            """;

    private final GeminiApi api;
    private final ObjectMapper objectMapper;

    public WeatherResolver(GeminiApi api, ObjectMapper objectMapper) {
        this.api = api;
        this.objectMapper = objectMapper;
    }

    /**
     * <p>⚠️ <b>LLM에는 친 그대로 보인다.</b> 공백·기호를 지운 {@code QueryNormalizer} 형태({@code 일주일치미금})를
     * 프롬프트에 넣으면 낱말 경계와 날짜 기호가 사라진다({@code 8/16 서울} → {@code 816서울}) — 제보된
     * 「일주일치 미금이 이틀치」의 자리였다. <b>캐시 키도 그 형태를 쓰지 않는다</b>({@link #cacheKey}) —
     * {@code 1/11 서울}과 {@code 11/1 서울}이 {@code 111서울} 한 칸을 쓰면 먼저 물은 날짜가 7일 동안 답한다.
     *
     * @return LLM이 읽은 지명과 기간. 아무것도 못 읽었으면 {@link Optional#empty()} — 호출자는 원문 그대로
     *         지오코딩을 시도한다({@code 파리}·{@code Tokyo} 같은 평범한 지명은 그걸로 걸린다)
     * @throws LlmJson.Failed LLM이 죽었을 때 — 호출자는 원문으로 지오코딩하되, 못 찾으면 「잠시 후 다시」다.
     *         예외라 캐시에 담기지 않는다
     */
    @Override
    @Cacheable(cacheNames = CacheNames.WEATHER_RESOLVE,
            key = "T(io.saiden.economyhelper.weather.adapter.out.llm.WeatherResolver).cacheKey(#a0)",
            unless = "#result == null")
    public Optional<ResolvedPlace> resolve(String query) {
        if (cacheKey(query).isEmpty()) {
            return Optional.empty();
        }
        String asTyped = query.strip();
        // ⚠️ usable에 readsNothing()을 넘긴다 — 안 그러면 전부 null인 파싱이 「성공」으로 7일
        //    캐시되어 WeatherFacade가 「지역을 안 적었다」와 「적었는데 못 찾았다」를 못 가른다.
        //    고장이면 던지고(LlmJson.Failed) 호출자가 원문 지오코딩으로 내려간다
        Optional<ResolvedPlace> resolved = LlmJson.ask(api, objectMapper,
                PROMPT.formatted(asTyped), Answer.class,
                "weather", asTyped, parsed -> !parsed.toPlace().readsNothing())
                .map(Answer::toPlace)
                .map(place -> daysLaterAsTyped(asTyped).map(n -> daysLater(place, n)).orElse(place));
        resolved.ifPresent(parsed -> log.info("[weather] '{}' → {} ({}), date={} offset={} days={} weekend={} weekday={}+{}w",
                asTyped, parsed.query(), parsed.country(), parsed.date(),
                parsed.offsetDays(), parsed.days(), parsed.asksWeekend(), parsed.weekday(), parsed.weekOffset()));
        return resolved;
    }

    /**
     * 사용자가 친 「N일 뒤·후」 — {@code 10일 뒤}·{@code 3일후}·{@code 사흘 뒤}·{@code 열흘 후}.
     *
     * <p>⚠️ <b>이것은 LLM에게 맡기지 않는다.</b> 「10일」만 보고 그달 10일({@code day=10})로 읽으면 엉뚱한 날이
     * 나가는데, 「뒤·후」가 붙은 숫자는 사용자가 친 글자에 있는 사실이다. 「10일」·「10일치」는 건드리지 않는다.
     */
    static Optional<Integer> daysLaterAsTyped(String typed) {
        String folded = cacheKey(typed);
        return digitsLater(folded).or(() -> nativeLater(folded));
    }

    /** {@code 10일 뒤}·{@code 3일후} — 앞뒤에 다른 숫자가 붙지 않은 한두 자리 수 + 「일」 + 「뒤·후」. */
    private static Optional<Integer> digitsLater(String text) {
        int i = 0;
        while (i < text.length()) {
            if (!Chars.isAsciiDigit(text.charAt(i))) {
                i++;
                continue;
            }
            int end = Chars.skipWhile(text, i, Chars::isAsciiDigit);
            if (end - i <= MAX_DAY_DIGITS && laterAfter(text, Chars.skipSpaces(text, end), "일")) {
                return Optional.of(Integer.parseInt(text.substring(i, end)));
            }
            i = end;
        }
        return Optional.empty();
    }

    /** {@code 사흘 뒤}·{@code 열흘 후} — 앞에서부터 처음 걸리는 고유어. */
    private static Optional<Integer> nativeLater(String text) {
        for (int i = 0; i < text.length(); i++) {
            for (int n = 0; n < NATIVE_DAYS.size(); n++) {
                if (laterAfter(text, i, NATIVE_DAYS.get(n))) {
                    // 「열하루」(11)는 「하루」 앞에 「열」이 붙은 말이다
                    return Optional.of(i > 0 && text.charAt(i - 1) == '열' ? n + 11 : n + 1);
                }
            }
        }
        return Optional.empty();
    }

    /** {@code at} 자리에 {@code word}가 있고, 공백을 건너 「뒤」나 「후」로 끝나는 낱말이 오는가. */
    private static boolean laterAfter(String text, int at, String word) {
        if (!text.startsWith(word, at)) {
            return false;
        }
        int end = at + word.length();
        int next = Chars.skipSpaces(text, end);
        if (next == text.length() || text.charAt(next) != '뒤' && text.charAt(next) != '후') {
            return false;
        }
        // 「3일 뒤까지」의 3일 뒤는 시작이 아니라 끝날이다 — 덮으면 물어본 오늘부터의 날들이 빠진다
        if (text.startsWith("까지", Chars.skipSpaces(text, next + 1))) {
            return false;
        }
        // 붙여 쓴 「10일뒤서울」은 그대로 읽는다 — 띄어 쓴 「후…」만 지명일 수 있다
        return next == end || endsWord(text, next + 1);
    }

    /** 「뒤·후」가 여기서 끝나는가 — 글자가 바로 이어지면 {@code 후쿠오카} 같은 지명이다. 조사와 「날씨」는 끝으로 본다. */
    private static boolean endsWord(String text, int at) {
        return at == text.length() || !Character.isLetterOrDigit(text.charAt(at))
                || LATER_TAILS.stream().anyMatch(tail -> text.startsWith(tail, at));
    }

    /** 며칠 뒤 하루로 고친다 — LLM이 같은 숫자로 채웠을 일자·요일·주말은 비운다. 며칠치는 둔다. */
    private static ResolvedPlace daysLater(ResolvedPlace place, int days) {
        return new ResolvedPlace(place.query(), place.country(), null, null, null,
                days, place.days(), null, null, null);
    }

    /**
     * 캐시 키 — 전각·대소문자를 접고 공백을 한 칸으로 줄일 뿐, <b>기호와 낱말 경계는 지킨다</b>
     * (날짜의 {@code /}·{@code .}·{@code -}가 뜻이다). {@code null}이면 빈 문자열.
     */
    public static String cacheKey(String query) {
        if (query == null) {
            return "";
        }
        String folded = Normalizer.normalize(query, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return Chars.collapseSpaces(folded);
    }

    /**
     * LLM이 준 JSON 그대로. 모르는 필드는 버린다 — 모델이 군더더기를 붙여도 해석이 죽지 않는다.
     *
     * <p>⚠️ <b>담기 전에 문자열을 다듬는다</b>({@link LlmJson#text}). 안 걸러내면
     * {@code countryCode=null}이 쿼리에 실려 나가 <b>헛호출을 한 번 태운 뒤</b> 원문으로
     * 폴백한다 — 지오코딩 조회가 조용히 두 배가 된다.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Answer(String query, String country, String date,
                  Integer month, Integer day,
                  Integer offsetDays, Integer days, Boolean weekend,
                  Integer weekday, Integer weekOffset) {

        ResolvedPlace toPlace() {
            return new ResolvedPlace(LlmJson.text(query), LlmJson.text(country), LlmJson.text(date),
                    month, day, offsetDays, days, weekend, weekday, weekOffset);
        }
    }
}
