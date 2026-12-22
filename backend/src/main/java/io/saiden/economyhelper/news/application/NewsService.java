package io.saiden.economyhelper.news.application;

import io.saiden.economyhelper.config.EconomyHelperProperties.Digest;
import io.saiden.economyhelper.config.EconomyHelperProperties;
import io.saiden.economyhelper.news.application.port.out.ArticleBuzz;
import io.saiden.economyhelper.news.application.port.out.ArticleFeed;
import io.saiden.economyhelper.news.application.port.out.RelevanceJudge;
import io.saiden.economyhelper.news.domain.Article;
import io.saiden.economyhelper.news.domain.KeywordGroup;
import io.saiden.economyhelper.news.domain.NewsCategory;
import io.saiden.economyhelper.news.domain.NewsSource;
import io.saiden.economyhelper.news.domain.PopularityScorer;
import io.saiden.economyhelper.news.domain.ScoredArticle;
import io.saiden.economyhelper.shared.support.Concurrently;
import io.saiden.economyhelper.shared.support.FailureReason;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 수집 → 랭킹. 번역까지 묶어 밖에 내놓는 것은 {@link NewsFacade}다.
 *
 * <p>검색어를 어떻게 {@link KeywordGroup}으로 만드는지는 여기서 다루지 않는다
 * ({@link QueryExpander}의 몫이다). 이 클래스는 완성된 개념 목록으로 걸러내고 순위를 매긴다.
 */
@Service
public class NewsService {

    private static final Logger log = LoggerFactory.getLogger(NewsService.class);

    /** 발행 시각이 이보다 더 미래면 피드의 시간대가 틀린 것이다 — {@link #recent}. */
    private static final Duration CLOCK_SKEW_TOLERANCE = Duration.ofHours(1);

    private final ArticleFeed feed;
    private final ArticleBuzz buzzClient;
    private final PopularityScorer scorer;
    private final RelevanceJudge relevanceJudge;
    private final Clock clock;
    private final Duration window;
    private final int llmCandidates;
    private final double relevanceThreshold;
    private final int searchResults;
    private final int cryptoResults;
    private final int economyResults;

    public NewsService(ArticleFeed feed,
                       ArticleBuzz buzzClient,
                       PopularityScorer scorer,
                       RelevanceJudge relevanceJudge,
                       Clock clock,
                       EconomyHelperProperties properties) {
        Digest digest = properties.digest();
        this.feed = feed;
        this.buzzClient = buzzClient;
        this.scorer = scorer;
        this.relevanceJudge = relevanceJudge;
        this.clock = clock;
        this.window = digest.window();
        this.llmCandidates = digest.llmCandidates();
        this.relevanceThreshold = digest.relevanceThreshold();
        this.searchResults = digest.searchResults();
        this.cryptoResults = digest.cryptoResults();
        this.economyResults = digest.economyResults();
    }

    /** 신선도 창 — 화면이 "최근 몇 시간"이라고 말하려면 같은 값을 봐야 한다. */
    public Duration window() {
        return window;
    }

    /**
     * 최근 창(기본 24시간) 안에 발행된 것 중 <b>무리마다 점수 상위 몇 건</b> — 정기 발송용.
     *
     * <p><b>코인과 경제를 따로 채운다</b>({@link NewsCategory}) — 통틀어 고르면 코인 기사가
     * 금융 일반 피드에 거의 안 실려 코인 뉴스가 하루도 안 나가는 날이 생긴다.
     * <b>모자란 무리는 다른 무리로 메우지 않는다</b>({@link #search}의 규칙과 같다).
     * <b>고르고 나서 다시 점수순으로 섞는다</b> — 통 제목 {@code 뉴스 3/10}의 {@code 3}이
     * 점수 3위라는 뜻을 지킨다. 요구사항은 ADR-0015.
     *
     * <p><b>매체를 가리지 않고 점수로 줄 세운다.</b> 매체별 정규화({@code feedRank})를 거친
     * 0~1 점수라 매체가 달라도 비교가 성립한다.
     *
     * <p><b>재테크 관련도가 임계값 이상인 기사만 후보로 삼는다.</b> 필터 없이 순위만 매기면
     * "EU 국경 검사로 공항 대기줄 두 배" 같은 기사가 상위로 뽑힌다 — 랭킹 네 항 중
     * 셋({@code feedRank}·{@code recency}·{@code buzz})이 주제를 전혀 모르기 때문이다.
     * 관련도를 <b>어떻게 재는지</b>는 {@link RelevanceJudge}(구현 {@code RelevanceScorer})가 정한다.
     *
     * <p>수집에 실패한 매체도 결과에서 빠질 뿐 나머지를 막지 않는다.
     * 이게 "한 소스가 죽어도 발송은 계속된다"의 실제 구현이다({@link #fetchEach}).
     *
     * @throws NewsFacade.Unavailable 매체가 <b>전부</b> 수집에 실패했을 때 — 브리핑은 뉴스 통만 빠지고
     *         ({@code DailyDigestJob.section}), 검색어 없는 {@code /news}는 「잠시 후 다시」다
     */
    public List<ScoredArticle> digest() {
        Instant now = clock.instant();
        List<NewsSource> sources = List.of(NewsSource.values());
        // 최근 창 안의 발행분만 남긴다 — 묵은 기사로 자리를 채우지 않는다
        List<List<Article>> fetchedBySource = fetchEach(sources);
        Map<NewsSource, Integer> feedSizes =
                PopularityScorer.feedSizes(fetchedBySource.stream().flatMap(List::stream).toList());
        List<List<Article>> recentBySource = fetchedBySource.stream().map(articles -> recent(articles, now)).toList();
        // HN 반응은 전 매체 기사를 모아 **한 번에** 묻는다(rank()와 같다) — 매체마다 물으면 HN 호출이 매체 수만큼 나간다
        Map<String, Integer> buzz = buzzClient.buzzByLink(
                recentBySource.stream().flatMap(List::stream).toList(), now);
        // 1) 매체마다 관련도 없이 먼저 줄을 세워 상위 몇 건만 후보로 남긴다
        List<List<Article>> candidatesBySource = IntStream.range(0, sources.size())
                .mapToObj(i -> candidatesOf(sources.get(i), recentBySource.get(i), feedSizes, buzz, now))
                .toList();
        // 2) 전 매체의 후보를 모아 재테크 관련도를 **한 번에** 매긴다 — 매체마다 물으면 브리핑 한 번이 Gemini 한도
        //    (60초에 12회)를 매체 수만큼 쓴다. 두 피드에 실린 같은 기사는 한 번만 묻는다(점수는 링크로 되찾는다).
        //    LLM이 실패하면 **전 매체가** 전부 통과다 — 무관한 기사가 섞일 수 있지만, 한 매체만 통과해 그 매체가
        //    브리핑을 차지하는 것보다 고르게 번지는 쪽이 낫다. 대체값은 캐시되지 않아 다음 틱이 다시 묻는다
        Map<String, Double> relevance = relevanceJudge.scoreAll(
                distinctByLink(candidatesBySource.stream().flatMap(List::stream).toList(), Article::link));
        // 3) 문턱과 순위는 다시 매체별로 — 피드 순위 정규화가 매체 단위다
        List<ScoredArticle> all = IntStream.range(0, sources.size())
                .mapToObj(i -> relevantOf(sources.get(i), candidatesBySource.get(i), feedSizes, relevance, buzz, now))
                .flatMap(List::stream)
                .sorted(Comparator.comparingDouble(ScoredArticle::score).reversed())
                .toList();
        return pickByCategory(all);
    }

    /**
     * 무리마다 할당량만큼 골라 다시 점수순으로 섞는다.
     *
     * @param all 전 매체의 관련 기사, 점수순. 두 매체에 실린 같은 기사가 두 번 있을 수 있다
     */
    private List<ScoredArticle> pickByCategory(List<ScoredArticle> all) {
        // ⚠️ 코인 섹션에 **한 사본이라도** 실렸으면 코인이다 — 중복 제거는 점수 높은 사본만 남기므로,
        //    남은 사본의 매체로 가르면 같은 기사가 날마다 코인·경제를 오가며 경제 자리를 먹는다
        Set<String> inCryptoSection = all.stream()
                .filter(scored -> scored.article().source().cryptoSection())
                .map(scored -> scored.article().link())
                .collect(Collectors.toSet());
        List<ScoredArticle> ranked = distinctByLink(all, scored -> scored.article().link());

        // 가르기 전에 링크로 한 번 걸렀으므로 한 기사가 두 무리에 앉을 수 없다.
        // 무리 안의 순서는 위에서 매긴 점수순 그대로다 (groupingBy는 값 목록의 등장 순서를 지킨다)
        Map<NewsCategory, List<ScoredArticle>> byCategory = ranked.stream()
                .collect(Collectors.groupingBy(scored -> inCryptoSection.contains(scored.article().link())
                        ? NewsCategory.CRYPTO
                        : NewsCategory.of(scored.article())));

        List<ScoredArticle> picked = new ArrayList<>(cryptoResults + economyResults);
        picked.addAll(quota(byCategory, NewsCategory.CRYPTO, cryptoResults));
        picked.addAll(quota(byCategory, NewsCategory.ECONOMY, economyResults));

        return picked.stream()
                .sorted(Comparator.comparingDouble(ScoredArticle::score).reversed())
                .toList();
    }

    /**
     * 무리 하나의 할당량만큼 — 모자라면 <b>모자란 채로</b> 돌려준다.
     *
     * <p>못 채운 자리를 로그로 남긴다. 조용히 짧게 나가면 「코인 뉴스가 왜 세 건인가」에
     * 답할 단서가 없다 — 소스가 죽은 것인지, 관련도 문턱에 걸린 것인지, 그 사이 코인 기사가
     * 없었던 것인지가 구분되지 않는다.
     */
    private static List<ScoredArticle> quota(Map<NewsCategory, List<ScoredArticle>> byCategory,
                                             NewsCategory category, int limit) {
        List<ScoredArticle> pool = byCategory.getOrDefault(category, List.of());
        if (pool.size() < limit) {
            log.info("[{}] 창 안의 기사가 {}건뿐이어서 할당량 {}건을 못 채웁니다 —"
                    + " 남은 자리를 다른 무리로 메우지 않습니다", category, pool.size(), limit);
        }
        return pool.stream().limit(limit).toList();
    }

    /**
     * 매체 하나의 관련도 후보 — 관련도 없이 줄을 세운 상위 몇 건이다. LLM에 전부 넣으면 프롬프트만 길어지고,
     * 이 단계의 점수는 주제를 모르지만(노출 순서·최신성·반응) 후보를 좁히는 데는 충분하다.
     *
     * @param articles 그 매체의 최근 창 안 발행분
     * @param buzz     전 매체를 모아 한 번에 물은 HN 반응
     */
    private List<Article> candidatesOf(NewsSource source, List<Article> articles,
                                       Map<NewsSource, Integer> feedSizes,
                                       Map<String, Integer> buzz, Instant now) {
        if (articles.isEmpty()) {
            log.warn("[{}] 최근 {} 발행분이 없어 이번 발송에서 제외합니다", source, window);
            return List.of();
        }
        return scorer.rankByRelevance(articles, feedSizes, Map.of(), buzz, now).stream()
                .limit(llmCandidates)
                .map(ScoredArticle::article)
                .toList();
    }

    /**
     * 매체 하나의 후보 중 재테크 관련도가 문턱 이상인 것들을 점수순으로. 그 매체가 죽거나 그 사이 재테크 기사가
     * 없으면 비어 있다. 상위 몇 건을 고르는 것은 {@link #digest()}가 전 매체를 모아 한다.
     *
     * @param relevance 전 매체 후보를 모아 한 번에 매긴 관련도(링크 → 0~1)
     */
    private List<ScoredArticle> relevantOf(NewsSource source, List<Article> candidates,
                                           Map<NewsSource, Integer> feedSizes,
                                           Map<String, Double> relevance,
                                           Map<String, Integer> buzz, Instant now) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<Article> relevant = candidates.stream()
                .filter(article -> relevance.getOrDefault(article.link(), 0.0) >= relevanceThreshold)
                .toList();
        if (relevant.isEmpty()) {
            log.info("[{}] 재테크 관련도가 {} 이상인 기사가 없어 이번 발송에서 제외합니다 (후보 {}건)",
                    source, relevanceThreshold, candidates.size());
            return List.of();
        }
        return scorer.rankByRelevance(relevant, feedSizes, relevance, buzz, now);
    }

    /**
     * <b>최근 {@code window} 안에 발행된</b> 기사만 남긴다.
     *
     * <p>신선도는 랭킹 점수에도 반영되지만({@code recency}), 그건 가중치의 한 항일 뿐이라
     * 피드 앞자리의 묵은 기사를 못 막는다. 그래서 하드 필터가 따로 있다.
     *
     * <p><b>날짜(KST 달력)가 아니라 경과 시간으로 자른다.</b> 우리가 읽는 것은 전부 외국 기사인데
     * KST 자정 경계는 그 매체의 하루를 둘로 쪼갠다 — 미국 동부 취재일(09:00~17:00 EDT)이
     * KST로는 22:00부터 다음 날 06:00까지라, 같은 사건을 다룬 기사들이 이틀로 갈린다.
     * 09시 브리핑 시점의 "오늘 KST"는 UTC 전날 15:00부터의 9시간뿐이기도 하다.
     *
     * <p>실측(2026-08-15): {@code /news 이더리움}이 빈손이었는데, 가장 최근 기사가
     * 23시간 18분 전({@code 08-14 21:36 KST}) 것이라 <b>하루도 안 지났는데 "어제"라서</b>
     * 잘려 나간 것이었다. 경과 시간으로 자르면 매체 소재지·발행 시각과 무관하게 창의 폭이 같다.
     */
    private List<Article> recent(List<Article> articles, Instant now) {
        Instant cutoff = now.minus(window);
        // 미래로 찍힌 기사도 자른다 — 시간대 오프셋이 틀린 피드(+9h)는 늘 「방금」이라 신선도 만점으로 1위를 독차지한다.
        // 매체 시계와 우리 시계의 오차만큼(1시간)은 봐준다
        Instant horizon = now.plus(CLOCK_SKEW_TOLERANCE);
        return articles.stream()
                .filter(article -> article.publishedAt().isAfter(cutoff) && !article.publishedAt().isAfter(horizon))
                .toList();
    }

    /**
     * 매체 전부를 동시에 긁는다 — 검색은 사용자가 화면을 보고 기다리는 자리라 순차로 도는 시간이
     * 그대로 체감된다. 검색어와 무관하므로 부르는 쪽이 검색어 확장(Gemini)과 <b>겹쳐</b> 부를 수 있다.
     */
    public List<Article> fetchAll() {
        return fetchEach(List.of(NewsSource.values())).stream()
                .flatMap(List::stream)
                .toList();
    }

    /**
     * 매체마다 긁는다 — 결과는 {@code sources}와 같은 순서이고, 실패한 매체는 빈 목록이다.
     *
     * <p>⚠️ <b>전부 실패하면 던진다.</b> 빈 목록으로 내주면 호출자가 「피드는 답했는데 걸린 게 없다」와 가르지
     * 못해 {@code /news}가 「찾지 못했습니다」로 답한다 — 사용자가 다시 묻지 않는다. 일부만 실패하면 긁은 것으로
     * 답한다(보충이 아니라 같은 답의 일부라 빠진 매체를 화면에 적지는 않는다).
     *
     * @throws NewsFacade.Unavailable 한 매체도 수집하지 못했을 때
     */
    private List<List<Article>> fetchEach(List<NewsSource> sources) {
        // 매체끼리는 서로를 기다릴 이유가 없어 겹쳐 돈다 — 가장 느린 매체 하나 만큼만 걸린다
        List<Optional<List<Article>>> fetched = Concurrently.map(sources, this::fetchOrSkip);
        if (fetched.stream().allMatch(Optional::isEmpty)) {
            throw new NewsFacade.Unavailable("피드 " + sources.size() + "곳이 전부 수집에 실패했습니다");
        }
        return fetched.stream().map(articles -> articles.orElse(List.of())).toList();
    }

    /** 한 매체의 실패는 그 매체만 빠진다 — 캐시 프록시가 던지는 것(Redis 장애)도 여기서 받는다. */
    private Optional<List<Article>> fetchOrSkip(NewsSource source) {
        try {
            return Optional.of(feed.fetch(source));
        } catch (RuntimeException e) {
            log.warn("[{}] 피드 수집 실패 — 이 매체는 건너뜁니다: {}", source, FailureReason.of(e));
            return Optional.empty();
        }
    }

    /**
     * 이미 긁은 기사({@link #fetchAll}) 중 검색어에 걸린 것.
     *
     * @param query 사용자가 친 원문. 주면 상위 후보를 <b>LLM으로 한 번 더 검증</b>한다 —
     *              문자열 매칭은 "본문에 한 번 스친" 기사도 통과시켜, 환율 기사가
     *              {@code /news 금리}의 1위가 되곤 했다. {@code null}이면 검증을 건너뛴다
     */
    public List<ScoredArticle> search(Collection<KeywordGroup> keywords, String query, List<Article> fetched) {
        List<KeywordGroup> groups = KeywordGroup.usable(keywords);
        if (groups.isEmpty()) {
            return List.of();
        }

        // 브리핑과 같은 신선도 창을 쓴다
        List<Article> matching = recent(distinctByLink(
                fetched.stream()
                        .filter(article -> matchesAny(article, groups))
                        .toList(), Article::link), clock.instant());

        // 걸린 게 적으면 그만큼만 나간다 — 자리를 채우려고 관련 없는 기사를 끌어오지 않는다
        return verified(rank(matching, PopularityScorer.feedSizes(fetched), groups), query).stream().limit(searchResults).toList();
    }

    /**
     * 상위 후보가 <b>정말 그 주제의 기사인지</b> LLM에 한 번 묻는다.
     *
     * <p>매칭은 후보를 좁히는 데까지만 쓴다({@link #search}의 {@code query} 참고).
     *
     * <p><b>전부 임계값 미만이면 빈 목록</b>이다 — 호출자는 "찾지 못했습니다"로 답한다.
     * 관련 없는 기사를 답이라고 내미는 것보다 못 찾았다고 하는 편이 낫다.
     *
     * <p>비용은 상위 몇 건 <b>한 번</b>이고 검색어+후보 조합으로 캐시된다. LLM이 죽으면
     * 전부 통과시켜 예전 동작으로 돌아간다 — 검증이 없어지는 것이지 검색이 죽는 것은 아니다.
     */
    private List<ScoredArticle> verified(List<ScoredArticle> ranked, String query) {
        if (query == null || query.isBlank() || ranked.isEmpty()) {
            return ranked;
        }
        List<ScoredArticle> candidates = ranked.stream().limit(llmCandidates).toList();
        Map<String, Double> relevance = relevanceJudge.scoreAll(
                candidates.stream().map(ScoredArticle::article).toList(), query);

        List<ScoredArticle> relevant = candidates.stream()
                .filter(scored -> relevance.getOrDefault(scored.article().link(), 0.0)
                        >= relevanceThreshold)
                .toList();
        if (relevant.isEmpty()) {
            log.info("[news] '{}'에 걸린 {}건 중 실제로 그 주제를 다루는 기사가 없습니다",
                    query, candidates.size());
        }
        return relevant;
    }

    private List<ScoredArticle> rank(List<Article> articles, Map<NewsSource, Integer> feedSizes,
                                     Collection<KeywordGroup> keywords) {
        if (articles.isEmpty()) {
            return List.of();
        }
        Instant now = clock.instant();
        // HN 조회는 여기서 한 번에 끝낸다 — PopularityScorer는 I/O를 모르는 순수 함수다
        Map<String, Integer> buzz = buzzClient.buzzByLink(articles, now);
        return scorer.rank(articles, feedSizes, keywords, buzz, now);
    }

    /**
     * 같은 기사가 두 번 나오지 않게 <b>링크로 한 번 거른다.</b>
     *
     * <p><b>같은 링크가 두 피드에 실릴 수 있다</b> — 한 매체가 섹션 피드를 둘 달면 그대로 두 건이 된다.
     * 실측(2026-08-19, 당시 Investing.com 본 섹션·암호화폐 섹션): {@code /news 금리} 3건 중 1번과
     * 3번이 <b>글자 그대로 같은 기사</b>였다.
     *
     * <p><b>앞의 것을 남긴다.</b> 브리핑은 점수순으로 정렬한 뒤 부르므로 남는 것이 더 높은
     * 점수이고, 검색은 피드 순서가 곧 편집자가 매긴 우선순위다.
     *
     * <p>{@code Set}으로 받지 않는다 — 순서가 곧 의미인 목록이다.
     */
    private static <T> List<T> distinctByLink(List<T> items, Function<T, String> link) {
        Set<String> seen = new LinkedHashSet<>();
        return items.stream().filter(item -> seen.add(link.apply(item))).toList();
    }

    private static boolean matchesAny(Article article, List<KeywordGroup> keywords) {
        String haystack = article.text().toLowerCase(Locale.ROOT);
        return keywords.stream().anyMatch(group -> group.matches(haystack));
    }
}
