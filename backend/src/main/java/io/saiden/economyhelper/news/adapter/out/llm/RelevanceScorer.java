package io.saiden.economyhelper.news.adapter.out.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.saiden.economyhelper.config.CacheNames;
import io.saiden.economyhelper.infrastructure.llm.GeminiApi;
import io.saiden.economyhelper.infrastructure.llm.LlmJson;
import io.saiden.economyhelper.news.application.port.out.RelevanceJudge;
import io.saiden.economyhelper.news.domain.Article;
import io.saiden.economyhelper.news.domain.PopularityScorer;
import io.saiden.economyhelper.shared.support.Chars;
import io.saiden.economyhelper.shared.support.Concurrently;
import io.saiden.economyhelper.shared.support.FailureReason;
import io.saiden.economyhelper.shared.support.Fingerprint;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * "이 기사가 재테크에 쓸모 있는가"를 0~1로 매긴다 — 정기 발송 랭킹의 의미 신호다.
 *
 * <p><b>왜 필요한가.</b> 랭킹 네 항 중 {@code feedRank}·{@code recency}·{@code buzz}는
 * 주제를 전혀 모른다(각각 RSS 노출 순서, 최신성, HN 반응이다). buzz는 커버리지가 매체당
 * 하루 ~4건이라 대부분 0점이기까지 하다. <b>기사가 무엇에 대한 것인지 아는 항은 이것뿐이다.</b>
 * 단어 목록으로는 대신할 수 없다 — 스테이블코인·AI 설비투자처럼 주제는 계속 새로 생기고,
 * 부분 문자열 매칭은 오탐을 낸다.
 *
 * <p><b>비용을 어떻게 통제하는가.</b> 기사 전체(최대 ~200건)를 하나씩 물으면 무료 티어를 태운다.
 * 호출자가 <b>로컬 점수로 후보를 좁혀</b> 넘기고, 여기서 <b>한 번에 묶어</b> 묻는다 —
 * 브리핑은 전 매체의 후보를 모아 한 번, 검색은 검색어 하나에 한 번이다.
 *
 * <p><b>실패하면 전부 통과시킨다</b>({@link #passAll}). 그날은 무관한 기사가 섞일 수 있지만
 * (AP 피드는 경제 전용이 아니다) 브리핑이 통째로 비는 것보다 낫다.
 */
@Component
public class RelevanceScorer implements RelevanceJudge {

    /** 애너테이션이 없는 캐시라 {@code CacheConfigTest}가 이 상수를 읽어 등록 누락을 잡는다. */
    public static final String CACHE = CacheNames.RELEVANCE;

    private static final Logger log = LoggerFactory.getLogger(RelevanceScorer.class);

    private static final String PROMPT = """
            아래는 경제 뉴스 매체의 기사 제목 목록입니다.
            각 제목이 **재테크(투자·자산관리)에 실질적으로 도움이 되는 뉴스**인지 0.0~1.0으로 매기세요.

            기준:
            - 0.8~1.0: 투자 판단에 바로 쓰이는 내용 — 금리·중앙은행, 물가·고용, 환율, 채권, 유가·원자재, 증시,
                       주요 기업 실적·인수합병, 암호화폐 시장. AI·반도체·빅테크·클라우드의 신제품·투자·규제처럼
                       산업과 주가를 움직이는 IT 소식도 여기다
            - 0.4~0.7: 시장이나 업종에 미치는 경로가 제목에서 분명한 정책·무역·지정학·산업 소식
            - 0.0~0.3: 사건·사고, 정치 공방, 스포츠·연예·문화, 생활·소비 팁, 직장 이야기, 사설·칼럼,
                       화제성 IT 이야기, 기사가 아닌 매체 안내 페이지

            규칙:
            - 경제 매체에 실렸다는 이유로 점수를 올리지 마세요. 애매하면 0.3 이하입니다.
            - **1번부터 %d번까지 빠짐없이**, 제목 앞의 번호를 키로 점수를 돌려주세요.
            - 설명 없이 JSON만: {"scores": {"1": 0.9, "2": 0.2, ...}}

            제목:
            %s
            """;

    /**
     * 검색어와의 관련도.
     *
     * <p>재테크 관련도와 <b>묻는 것이 다르다.</b> 여기서는 주제가 재테크인지가 아니라
     * "사용자가 찾는 그것을 <b>다루는</b> 기사인지"를 본다 — 한 줄 언급과 그 주제의 기사는
     * 사용자에게 전혀 다른 답이다.
     */
    private static final String SEARCH_PROMPT = """
            사용자가 '%s'에 대한 뉴스를 찾고 있습니다.
            아래 기사 제목들이 그 주제를 **실제로 다루는** 기사인지 0.0~1.0으로 매기세요.

            기준:
            - 0.8~1.0: 그 주제가 기사의 핵심이다
            - 0.4~0.7: 그 주제를 비중 있게 다루지만 핵심은 아니다
            - 0.0~0.3: 스쳐 지나가듯 언급했거나 무관하다. 같은 단어가 다른 뜻으로 쓰인 경우도 여기다

            규칙:
            - 검색어가 한국어여도 영문 기사에서 같은 개념을 가리키면 관련 있는 것입니다.
            - **1번부터 %d번까지 빠짐없이**, 제목 앞의 번호를 키로 점수를 돌려주세요.
            - 설명 없이 JSON만: {"scores": {"1": 0.9, "2": 0.2, ...}}

            제목:
            %s
            """;

    private final GeminiApi api;
    private final ObjectMapper objectMapper;
    private final CacheManager cacheManager;

    public RelevanceScorer(GeminiApi api, ObjectMapper objectMapper, CacheManager cacheManager) {
        this.api = api;
        this.objectMapper = objectMapper;
        this.cacheManager = cacheManager;
    }

    /**
     * 후보들의 재테크 관련도를 매긴다 — 캐시에 없는 기사만 모아 한 번에 묻는다({@link #score}).
     *
     * @return 기사 링크 → 0~1. 실패해도 예외를 던지지 않는다 — 발송이 멈추면 안 된다
     */
    @Override
    public Map<String, Double> scoreAll(List<Article> candidates) {
        return score(candidates, "finance|",
                misses -> PROMPT.formatted(misses.size(), titlesOf(misses)), "재테크 관련도");
    }

    /**
     * 후보들이 <b>검색어와</b> 관련 있는지를 한 번에 매긴다 — {@code /news {검색어}}용.
     *
     * <p><b>왜 문자열 매칭만으로는 부족한가.</b> {@code /news 금리}는 본문에 {@code rate}가
     * 한 번 스친 기사도 통과시킨다. 그러면 "환율 기사인데 금리를 한 줄 언급"한 것이 1위가 되고,
     * 사용자는 검색이 엉뚱한 답을 준다고 느낀다. 매칭은 후보를 좁히는 데까지만 쓰고,
     * <b>정말 그 주제의 기사인지는 의미를 아는 쪽</b>이 판단해야 한다.
     *
     * <p>비용은 {@link #scoreAll(List)}과 같다 — 같은 검색어로 이미 채점한 기사는 다시 묻지 않는다.
     */
    @Override
    public Map<String, Double> scoreAll(List<Article> candidates, String query) {
        return score(candidates, "search|" + foldedQuery(query) + "|",
                misses -> SEARCH_PROMPT.formatted(query, misses.size(), titlesOf(misses)),
                "'" + query + "' 관련도");
    }

    /**
     * 캐시에 있는 점수는 그대로 쓰고 <b>없는 기사만 묶어 Gemini를 한 번</b> 부른다.
     *
     * <p>묶음째 캐시하던 때는 기사 하나만 새로 떠도 후보 전체를 다시 물었다. 호출 횟수는 그때와 같이 최대
     * 한 번이고, 전부 캐시에 있으면 0번이다.
     *
     * <p>끝내 점수를 모르는 기사는 뺀다. 다만 아는 것이 절반도 안 되면 고장으로 보고 전부 통과시킨다 —
     * 그대로 믿으면 브리핑이 거의 빈다.
     */
    private Map<String, Double> score(List<Article> candidates, String keyPrefix,
                                      Function<List<Article>, String> prompt, String what) {
        List<Optional<Double>> cached = Concurrently.map(candidates, article -> find(keyPrefix + fingerprintOf(article)));
        Map<String, Double> known = new HashMap<>();
        List<Article> misses = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            Article article = candidates.get(i);
            cached.get(i).ifPresentOrElse(score -> known.put(article.link(), score), () -> misses.add(article));
        }
        if (misses.isEmpty()) {
            return known;
        }

        try {
            Map<Article, Double> fresh = byLlm(misses, prompt.apply(misses));
            fresh.forEach((article, score) -> known.put(article.link(), score));
            Concurrently.map(List.copyOf(fresh.entrySet()), entry -> {
                put(keyPrefix + fingerprintOf(entry.getKey()), entry.getValue());
                return Boolean.TRUE;
            });
        } catch (Exception e) {
            log.error("[relevance] {} LLM 채점 실패: {}", what, FailureReason.of(e));
        }

        if (known.size() * 2 < candidates.size()) {
            log.error("[relevance] {} 후보 {}건 중 {}건만 점수가 있습니다 — 전부 통과시킵니다",
                    what, candidates.size(), known.size());
            return passAll(candidates);
        }
        if (known.size() < candidates.size()) {
            log.warn("[relevance] {} 후보 {}건 중 {}건만 점수가 있습니다 — 나머지는 뺍니다",
                    what, candidates.size(), known.size());
        }
        return known;
    }

    /** ⚠️ 캐시를 직접 부르므로 {@code CacheErrorConfig}를 안 탄다 — Redis 장애를 여기서 미스로 바꾼다. */
    private Optional<Double> find(String key) {
        Cache cache = cacheManager.getCache(CACHE);
        if (cache == null) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(cache.get(key, Double.class));
        } catch (RuntimeException e) {
            log.warn("[cache] {} 읽기 실패 — 다시 채점합니다: {}", CACHE, FailureReason.of(e));
            return Optional.empty();
        }
    }

    /** 담기 실패는 건너뛴다 — 점수는 이미 나왔다. */
    private void put(String key, Double score) {
        Cache cache = cacheManager.getCache(CACHE);
        if (cache == null) {
            return;
        }
        try {
            cache.put(key, score);
        } catch (RuntimeException e) {
            log.warn("[cache] {} 쓰기 실패 — 담지 않습니다: {}", CACHE, FailureReason.of(e));
        }
    }

    private static String titlesOf(List<Article> candidates) {
        return IntStream.range(0, candidates.size())
                .mapToObj(i -> (i + 1) + ". " + candidates.get(i).title())
                .collect(Collectors.joining("\n"));
    }

    /** @return 채점된 기사만 — 답에서 빠진 번호는 담지 않는다 */
    private Map<Article, Double> byLlm(List<Article> articles, String prompt) {
        Scores parsed = LlmJson.read(objectMapper, api.generate(prompt), Scores.class);
        if (parsed == null || parsed.scores() == null) {
            throw new IllegalStateException("관련도 응답에 scores가 없습니다");
        }
        Map<Article, Double> scored = new HashMap<>();
        for (int i = 0; i < articles.size(); i++) {
            Double score = parsed.scores().get(i + 1);
            if (score != null) {
                scored.put(articles.get(i), PopularityScorer.clamp(score));
            }
        }
        return scored;
    }

    /**
     * 폴백 — <b>전부 통과시킨다.</b> 담지 않는다 — 담으면 일시 실패가 7일 남는다.
     *
     * <p>키워드 사전으로 내려가지 않는다. 낱말로는 주제를 가릴 수 없다(클래스 주석). 대가로
     * 경제 전용이 아닌 AP 피드의 무관한 기사가 섞일 수 있다(2026-12-22 실측, ADR-0015).
     */
    private static Map<String, Double> passAll(List<Article> candidates) {
        Map<String, Double> byLink = new HashMap<>();
        for (Article article : candidates) {
            byLink.put(article.link(), 1.0);
        }
        return byLink;
    }

    /**
     * 기사의 지문 — <b>링크와 제목</b>이다.
     *
     * <p>채점하는 것은 제목이다. 링크만 넣으면 매체가 같은 URL 아래 제목을 고쳤을 때(CNBC가 그런다)
     * 옛 제목의 점수가 새 제목에 TTL 내내 붙는다 — 틀린 값이다.
     */
    private static String fingerprintOf(Article article) {
        return Fingerprint.of(article.link() + "\n" + article.title(), 16);
    }

    /**
     * 검색어를 키에 넣을 모양으로 — <b>대소문자와 공백만</b> 접는다.
     *
     * <p>⚠️ 기호는 지우지 않는다. 지우면 {@code S&P}와 {@code SP}가 한 키가 되어 남의 점수를 받는다.
     */
    private static String foldedQuery(String query) {
        return Chars.collapseSpaces(query.toLowerCase(Locale.ROOT));
    }

    /** @param scores 제목 번호(1부터) → 점수. 번호로 받아야 하나가 빠져도 나머지의 짝이 밀리지 않는다 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Scores(Map<Integer, Double> scores) {}
}
