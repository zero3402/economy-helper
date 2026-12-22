package io.saiden.economyhelper.news.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.saiden.economyhelper.config.EconomyHelperProperties.Feed;
import io.saiden.economyhelper.news.adapter.out.feed.FeedFetcher;
import io.saiden.economyhelper.news.adapter.out.hackernews.HackerNewsApi;
import io.saiden.economyhelper.news.adapter.out.hackernews.HackerNewsBuzzClient;
import io.saiden.economyhelper.news.adapter.out.llm.RelevanceScorer;
import io.saiden.economyhelper.news.application.port.out.ArticleFeed;
import io.saiden.economyhelper.news.domain.Article;
import io.saiden.economyhelper.news.domain.KeywordGroup;
import io.saiden.economyhelper.news.domain.NewsCategory;
import io.saiden.economyhelper.news.domain.NewsSource;
import io.saiden.economyhelper.news.domain.PopularityScorer;
import io.saiden.economyhelper.news.domain.RankingWeights;
import io.saiden.economyhelper.news.domain.ScoredArticle;
import io.saiden.economyhelper.testsupport.TestProperties;
import io.saiden.economyhelper.testsupport.TestRetries;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** 수집 실패가 발송 전체를 막지 않는지, 그리고 두 진입점이 공유할 로직이 맞는지 고정한다. */
class NewsServiceTest {

    private static final Instant NOW = Instant.parse("2026-08-11T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** 예전 필터("키워드가 하나도 안 걸리면 제외")와 같은 뜻이 되도록 0보다 크게만 잡는다. */
    private static final double RELEVANCE_THRESHOLD = 0.01;
    /** 신선도 창 — 날짜가 아니라 경과 시간이다. 운영 기본값과 같은 24시간으로 둔다. */
    private static final Duration WINDOW = Duration.ofHours(24);

    /** 건수는 운영 기본값과 같이 둔다 — 테스트만 작게 잡으면 상한 근처의 동작을 못 본다. */
    private static final int SEARCH_RESULTS = 5;
    private static final int CRYPTO_RESULTS = 5;
    private static final int ECONOMY_RESULTS = 5;

    @Test
    @DisplayName("스쳐 지나간 기사는 답이 아니다 — 관련 없는 걸 주느니 못 찾았다고 한다")
    void searchDropsArticlesTheLlmRejects() {
        NewsService service = service(Map.of(
                NewsSource.CNBC, List.of(article(NewsSource.CNBC, "Fed signals rate cut", 0))),
                rejectingSearchScorer());

        assertThat(service.search(groups("rate"), "금리", service.fetchAll())).isEmpty();
    }

    @Test
    @DisplayName("검색어 원문을 안 주면 LLM 검증을 건너뛴다 — 예전 경로가 그대로 남는다")
    void searchWithoutQuerySkipsVerification() {
        NewsService service = service(Map.of(
                NewsSource.CNBC, List.of(article(NewsSource.CNBC, "Fed signals rate cut", 0))),
                rejectingSearchScorer());

        assertThat(service.search(groups("rate"), null, service.fetchAll())).isNotEmpty();
    }

    @Test
    @DisplayName("상위 몇 건까지만 준다 — 걸린 게 많다고 다 쏟아내지 않는다")
    void capsSearchResults() {
        NewsService service = service(Map.of(NewsSource.CNBC, List.of(
                article(NewsSource.CNBC, "Fed signals rate cut", 0),
                article(NewsSource.CNBC, "Rate hike is off the table", 1),
                article(NewsSource.CNBC, "Traders price in a rate move", 2),
                article(NewsSource.CNBC, "Rate outlook shifts again", 3),
                article(NewsSource.CNBC, "Another rate story", 4),
                article(NewsSource.CNBC, "One more rate story", 5))));

        assertThat(service.search(groups("rate"), "금리", service.fetchAll())).hasSize(SEARCH_RESULTS);
    }

    @Test
    @DisplayName("검색은 무리로 가르지 않는다 — 검색어 하나에 대한 답이라 코인·경제를 나눌 이유가 없다")
    void searchIgnoresCategories() {
        // 코인 기사 넷과 경제 기사 넷이 같은 검색어에 걸리면, 무리 할당량과 무관하게
        // 점수 상위 다섯 건이 나간다. digest()만 무리를 안다
        NewsService service = service(Map.of(
                NewsSource.COINDESK, List.of(
                        article(NewsSource.COINDESK, "Bitcoin rate bets grow", 0),
                        article(NewsSource.COINDESK, "Ethereum rate outlook", 1),
                        article(NewsSource.COINDESK, "Crypto rate hedges", 2),
                        article(NewsSource.COINDESK, "Stablecoin rate spread", 3)),
                NewsSource.CNBC, List.of(
                        article(NewsSource.CNBC, "Fed rate cut nears", 0),
                        article(NewsSource.CNBC, "Rate hike off the table", 1),
                        article(NewsSource.CNBC, "Rate outlook shifts", 2),
                        article(NewsSource.CNBC, "Rate traders regroup", 3))));

        assertThat(service.search(groups("rate"), "금리", service.fetchAll())).hasSize(SEARCH_RESULTS);
    }

    @Test
    @DisplayName("같은 기사가 두 피드에 실려도 한 번만 나간다 — 같은 링크가 두 피드에 실릴 수 있다")
    void neverShowsTheSameArticleTwice() {
        // 같은 기사가 두 피드에 실리면 그대로 두 건이 됐다 — 실측(2026-08-19, 당시 Investing.com 본 섹션과
        // 암호화폐 섹션)으로 /news 금리 3건 중 1번과 3번이 글자 그대로 같은 기사였다
        Article shared = article(NewsSource.CNBC, "Rate cut bets grow", 0);
        Article alsoInCrypto = new Article(NewsSource.COINDESK, shared.title(), null,
                shared.link(), shared.publishedAt(), 0);
        NewsService service = service(Map.of(
                NewsSource.CNBC, List.of(shared),
                NewsSource.COINDESK, List.of(alsoInCrypto)));

        assertThat(service.search(groups("rate"), "금리", service.fetchAll()))
                .as("링크가 같으면 같은 기사다")
                .hasSize(1);
        assertThat(service.digest()).hasSize(1);
    }

    @Test
    @DisplayName("코인 피드에도 실린 기사는 코인 자리에 앉는다 — 어느 사본이 이겼느냐로 무리가 바뀌지 않는다")
    void anArticleAlsoInTheCryptoSectionTakesACryptoSlot() {
        // 같은 링크가 경제 피드와 코인 피드에 함께 실리면 링크 중복 제거가 점수 높은 사본 하나만 남긴다.
        // 무리를 그 사본의 매체로 정하면 같은 기사가 날마다 코인·경제를 오가고 경제 자리를 하나 먹는다
        Article shared = article(NewsSource.CNBC, "Treasury yields edge higher", 0);
        // 코인 피드에서는 꼴찌라 경제 피드 사본(1위)이 이긴다 — 그래도 코인이어야 한다
        Article alsoInCrypto = new Article(NewsSource.COINDESK, shared.title(), null,
                shared.link(), shared.publishedAt(), 5);
        List<Article> economy = List.of(
                article(NewsSource.CNBC, "econ a", 1),
                article(NewsSource.CNBC, "econ b", 2),
                article(NewsSource.CNBC, "econ c", 3),
                article(NewsSource.CNBC, "econ d", 4),
                article(NewsSource.CNBC, "econ e", 5));
        NewsService service = service(Map.of(
                NewsSource.CNBC, java.util.stream.Stream.concat(
                        java.util.stream.Stream.of(shared), economy.stream()).toList(),
                NewsSource.COINDESK, List.of(
                        article(NewsSource.COINDESK, "crypto a", 0),
                        article(NewsSource.COINDESK, "crypto b", 1),
                        article(NewsSource.COINDESK, "crypto c", 2),
                        article(NewsSource.COINDESK, "crypto d", 3),
                        article(NewsSource.COINDESK, "crypto e", 4),
                        alsoInCrypto)));

        List<ScoredArticle> digest = service.digest();

        assertThat(digest).extracting(scored -> scored.article().link())
                .as("경제 다섯 자리는 경제 기사 다섯이 받는다 — 공유 기사가 하나를 먹으면 안 된다")
                .containsAll(economy.stream().map(Article::link).toList());
    }

    @Test
    @DisplayName("걸린 게 상한보다 적으면 그만큼만 — 자리를 채우려 관련 없는 기사를 끌어오지 않는다")
    void returnsFewerThanTheCapWhenThatIsAllThereIs() {
        NewsService service = service(Map.of(NewsSource.CNBC, List.of(
                article(NewsSource.CNBC, "Fed signals rate cut", 0))));

        assertThat(service.search(groups("rate"), "금리", service.fetchAll())).hasSize(1);
    }

    @Test
    @DisplayName("검색은 최근 창 안의 발행분만 남긴다 — 날짜가 아니라 경과 시간으로 자른다")
    void searchKeepsOnlyRecent() {
        NewsService service = service(Map.of(NewsSource.CNBC, List.of(
                article(NewsSource.CNBC, "Rate cut today", 0),
                aged(NewsSource.CNBC, "Old rate story", 1, Duration.ofHours(25)))));

        List<ScoredArticle> result = service.search(groups("rate"), "금리", service.fetchAll());

        assertThat(result).hasSize(1);
        assertThat(result.get(0).article().title()).isEqualTo("Rate cut today");
    }

    @Test
    @DisplayName("23시간 전 기사는 살아남는다 — KST 달력으로 '어제'여도 하루가 안 지났다")
    void keepsArticleFromYesterdayInKstButWithinWindow() {
        // 실측(2026-08-15): /news 이더리움이 빈손이던 이유가 이것이었다. 가장 최근 기사가
        // 23시간 18분 전(08-14 21:36 KST)이라 날짜로 자르면 '어제'가 되어 사라졌다
        NewsService service = service(Map.of(NewsSource.BBC, List.of(
                aged(NewsSource.BBC, "Bitcoin and ethereum prices today", 0,
                        Duration.ofHours(23)))));

        assertThat(service.search(groups("ethereum"), "이더리움", service.fetchAll()))
                .singleElement()
                .satisfies(scored -> assertThat(scored.article().title()).contains("ethereum"));
    }

    @Test
    @DisplayName("미래로 찍힌 기사는 뺀다 — 시간대 오프셋이 틀린 피드(+9h)는 늘 「방금」이라 신선도 만점으로 1위를 독차지한다")
    void dropsArticlesDatedWellIntoTheFuture() {
        NewsService service = service(Map.of(NewsSource.CNBC, List.of(
                article(NewsSource.CNBC, "Rate cut today", 0),
                ahead(NewsSource.CNBC, "Rate story from the future", 1, Duration.ofHours(2)))));

        List<ScoredArticle> result = service.search(groups("rate"), "금리", service.fetchAll());

        assertThat(result).extracting(scored -> scored.article().title()).containsExactly("Rate cut today");
    }

    @Test
    @DisplayName("30분 앞선 기사는 살아남는다 — 매체 시계와 우리 시계의 오차까지 버리면 방금 난 기사가 빠진다")
    void keepsArticleSlightlyAheadOfOurClock() {
        NewsService service = service(Map.of(NewsSource.CNBC, List.of(
                ahead(NewsSource.CNBC, "Rate cut in thirty minutes", 0, Duration.ofMinutes(30)))));

        assertThat(service.search(groups("rate"), "금리", service.fetchAll())).hasSize(1);
    }

    @Test
    @DisplayName("브리핑은 코인과 경제를 각자 제 할당량만큼 채운다 — 통틀어 상위 N건이 아니다")
    void digestFillsEachCategoryQuota() {
        NewsService service = service(Map.of(
                NewsSource.COINDESK, List.of(
                        article(NewsSource.COINDESK, "coin a", 0),
                        article(NewsSource.COINDESK, "coin b", 1),
                        article(NewsSource.COINDESK, "coin c", 2),
                        article(NewsSource.COINDESK, "coin d", 3),
                        article(NewsSource.COINDESK, "coin e", 4),
                        article(NewsSource.COINDESK, "coin f", 5)),
                NewsSource.CNBC, List.of(
                        article(NewsSource.CNBC, "cnbc a", 0),
                        article(NewsSource.CNBC, "cnbc b", 1),
                        article(NewsSource.CNBC, "cnbc c", 2),
                        article(NewsSource.CNBC, "cnbc d", 3),
                        article(NewsSource.CNBC, "cnbc e", 4),
                        article(NewsSource.CNBC, "cnbc f", 5),
                        aged(NewsSource.CNBC, "cnbc old", 6, Duration.ofHours(25)))));

        List<ScoredArticle> digest = service.digest();

        assertThat(digest).hasSize(CRYPTO_RESULTS + ECONOMY_RESULTS);
        assertThat(digest).filteredOn(scored ->
                        NewsCategory.of(scored.article()) == NewsCategory.CRYPTO)
                .hasSize(CRYPTO_RESULTS);
        assertThat(digest).filteredOn(scored ->
                        NewsCategory.of(scored.article()) == NewsCategory.ECONOMY)
                .hasSize(ECONOMY_RESULTS);
        assertThat(digest).as("창을 벗어난 기사는 빠진다")
                .allSatisfy(scored -> assertThat(scored.article().title()).doesNotContain("old"));
    }

    @Test
    @DisplayName("모자란 무리는 다른 무리로 메우지 않는다 — 코인이 둘뿐인 날은 일곱 건이 나간다")
    void digestDoesNotBackfillAShortCategory() {
        // 메우면 사용자가 요구한 다섯 대 다섯이 조용히 다른 것이 된다
        NewsService service = service(Map.of(
                NewsSource.COINDESK, List.of(
                        article(NewsSource.COINDESK, "coin a", 0),
                        article(NewsSource.COINDESK, "coin b", 1)),
                NewsSource.CNBC, List.of(
                        article(NewsSource.CNBC, "cnbc a", 0),
                        article(NewsSource.CNBC, "cnbc b", 1),
                        article(NewsSource.CNBC, "cnbc c", 2),
                        article(NewsSource.CNBC, "cnbc d", 3),
                        article(NewsSource.CNBC, "cnbc e", 4),
                        article(NewsSource.CNBC, "cnbc f", 5),
                        article(NewsSource.CNBC, "cnbc g", 6),
                        article(NewsSource.CNBC, "cnbc h", 7))));

        assertThat(service.digest()).hasSize(2 + ECONOMY_RESULTS);
    }

    @Test
    @DisplayName("일반 피드의 코인 기사도 코인 자리를 받는다 — 점수로는 꼴찌여도 그렇다")
    void reservesACryptoSlotForACryptoArticleFromAGeneralFeed() {
        // 코인 기사가 금융 일반 피드에 드물게 실린다는 것은 '드물다'는 뜻이지 '없다'는
        // 뜻이 아니다. 통틀어 상위 N건이던 때는 이 기사가 피드 꼴찌라 통째로 밀려났다
        NewsService service = service(Map.of(NewsSource.CNBC, List.of(
                article(NewsSource.CNBC, "cnbc a", 0),
                article(NewsSource.CNBC, "cnbc b", 1),
                article(NewsSource.CNBC, "cnbc c", 2),
                article(NewsSource.CNBC, "cnbc d", 3),
                article(NewsSource.CNBC, "cnbc e", 4),
                article(NewsSource.CNBC, "cnbc f", 5),
                article(NewsSource.CNBC, "Bitcoin ETF inflows hit a record", 6))));

        List<ScoredArticle> digest = service.digest();

        assertThat(digest).as("경제 다섯 + 코인 하나").hasSize(ECONOMY_RESULTS + 1);
        assertThat(digest).anySatisfy(scored ->
                assertThat(scored.article().title()).isEqualTo("Bitcoin ETF inflows hit a record"));
    }

    @Test
    @DisplayName("고른 뒤 다시 점수순으로 섞는다 — 통 제목의 번호가 '점수 몇 위'라는 뜻을 지킨다")
    void digestIsOrderedByScoreNotByCategory() {
        NewsService service = service(Map.of(
                NewsSource.COINDESK, List.of(
                        article(NewsSource.COINDESK, "coin a", 0),
                        article(NewsSource.COINDESK, "coin b", 1)),
                NewsSource.CNBC, List.of(
                        article(NewsSource.CNBC, "cnbc a", 0),
                        article(NewsSource.CNBC, "cnbc b", 1))));

        List<ScoredArticle> digest = service.digest();

        assertThat(digest).hasSize(4);
        assertThat(digest).isSortedAccordingTo(
                java.util.Comparator.comparingDouble(ScoredArticle::score).reversed());
    }

    @Test
    @DisplayName("걸리는 기사가 없으면 빈 결과")
    void searchReturnsEmptyWhenNothingMatches() {
        NewsService service = service(Map.of(
                NewsSource.CNBC, List.of(article(NewsSource.CNBC, "Oil prices climb", 0))));

        assertThat(service.search(groups("비트코인"), null, service.fetchAll())).isEmpty();
    }

    @Test
    @DisplayName("키워드가 비면 전체를 훑지 않고 곧바로 빈 결과 — 토큰화는 QueryExpander의 몫이다")
    void searchRejectsEmptyKeywords() {
        NewsService service = service(Map.of());
        assertThat(service.search(groups(), null, service.fetchAll())).isEmpty();
        assertThat(service.search(null, null, service.fetchAll())).isEmpty();
        assertThat(service.search(List.of(KeywordGroup.of()), null, service.fetchAll())).isEmpty();
    }

    @Test
    @DisplayName("브리핑은 HN 반응을 전 매체 기사를 모아 한 번만 묻는다 — 매체 수만큼 묻지 않는다")
    void digestAsksForBuzzOnceAcrossAllSources() {
        Article main = article(NewsSource.CNBC, "Treasury yields edge higher", 0);
        Article crypto = article(NewsSource.COINDESK, "Bitcoin slips", 0);
        StubBuzzClient buzz = new StubBuzzClient();
        NewsService service = service(Map.of(
                NewsSource.CNBC, List.of(main),
                NewsSource.COINDESK, List.of(crypto)), passAll(), buzz);

        assertThat(service.digest()).hasSize(2);
        assertThat(buzz.asked).hasSize(1);
        assertThat(buzz.asked.getFirst()).containsExactlyInAnyOrder(main, crypto);
    }

    @Test
    @DisplayName("브리핑은 매체별로 문턱을 건다 — 한 매체가 통째로 미달이어도 다른 매체의 기사는 그대로 나간다")
    void digestAppliesTheThresholdPerSource() {
        RecordingJudge judge = new RecordingJudge();
        NewsService service = service(Map.of(
                NewsSource.CNBC, List.of(
                        article(NewsSource.CNBC, "Fed holds rates steady", 0),
                        article(NewsSource.CNBC, "noise: airport queues double", 1)),
                NewsSource.BBC, List.of(
                        article(NewsSource.BBC, "noise: royal visit schedule", 0),
                        article(NewsSource.BBC, "noise: weekend weather", 1)),
                NewsSource.COINDESK, List.of(
                        article(NewsSource.COINDESK, "Bitcoin climbs past resistance", 0))), judge);

        List<ScoredArticle> digest = service.digest();

        assertThat(digest).extracting(scored -> scored.article().title())
                .containsExactlyInAnyOrder("Fed holds rates steady", "Bitcoin climbs past resistance");
        assertThat(digest).isSortedAccordingTo(
                java.util.Comparator.comparingDouble(ScoredArticle::score).reversed());
    }

    @Test
    @DisplayName("브리핑은 재테크 관련도를 전 매체 후보를 모아 한 번만 묻는다 — 매체마다 물으면 Gemini 한도를 매체 수만큼 쓴다")
    void digestAsksForRelevanceOnceAcrossAllSources() {
        RecordingJudge judge = new RecordingJudge();
        Article fed = article(NewsSource.CNBC, "Fed holds rates steady", 0);
        Article bitcoin = article(NewsSource.COINDESK, "Bitcoin climbs past resistance", 0);
        Article yields = article(NewsSource.BBC, "Gilt yields ease", 0);
        NewsService service = service(Map.of(
                NewsSource.CNBC, List.of(fed),
                NewsSource.COINDESK, List.of(bitcoin),
                NewsSource.BBC, List.of(yields)), judge);

        assertThat(service.digest()).hasSize(3);
        assertThat(judge.asked).hasSize(1);
        assertThat(judge.asked.getFirst()).containsExactlyInAnyOrder(fed, bitcoin, yields);
    }

    @Test
    @DisplayName("두 피드에 실린 같은 기사는 관련도를 한 번만 묻는다 — 점수는 링크로 두 피드가 함께 쓴다")
    void digestAsksOnceForAnArticleCarriedByTwoFeeds() {
        RecordingJudge judge = new RecordingJudge();
        Article shared = article(NewsSource.CNBC, "Rate cut bets grow", 0);
        Article alsoInCrypto = new Article(NewsSource.COINDESK, shared.title(), null,
                shared.link(), shared.publishedAt(), 0);
        NewsService service = service(Map.of(
                NewsSource.CNBC, List.of(shared),
                NewsSource.COINDESK, List.of(alsoInCrypto)), judge);

        assertThat(service.digest()).hasSize(1);
        assertThat(judge.asked.getFirst()).extracting(Article::link).containsExactly(shared.link());
    }

    @Test
    @DisplayName("매체마다 후보 수를 따로 자른다 — 기사가 많은 매체가 관련도 후보를 독차지하지 않는다")
    void digestLimitsCandidatesPerSource() {
        RecordingJudge judge = new RecordingJudge();
        List<Article> many = java.util.stream.IntStream.range(0, 12)
                .mapToObj(rank -> article(NewsSource.CNBC, "Market story " + rank, rank))
                .toList();
        NewsService service = service(Map.of(
                NewsSource.CNBC, many,
                NewsSource.BBC, List.of(article(NewsSource.BBC, "Gilt yields ease", 0))), judge);

        service.digest();

        assertThat(judge.asked.getFirst())
                .as("CNBC는 여덟(llm-candidates)까지, BBC는 가진 하나")
                .hasSize(9);
    }

    /** 제목이 {@code noise}로 시작하면 0점, 아니면 0.9점 — 결정적이다. 무엇을 몇 번 물었는지 기록한다. */
    private static final class RecordingJudge extends RelevanceScorer {
        private final List<List<Article>> asked = new java.util.concurrent.CopyOnWriteArrayList<>();

        private RecordingJudge() {
            super(null, null, null);
        }

        @Override
        public Map<String, Double> scoreAll(List<Article> candidates) {
            asked.add(List.copyOf(candidates));
            return candidates.stream().collect(java.util.stream.Collectors.toMap(
                    Article::link, article -> article.title().startsWith("noise") ? 0.0 : 0.9, (x, y) -> x));
        }
    }

    /** 검색어와 무관하다고 답하는 LLM — 매칭은 됐지만 스쳐 지나간 기사의 상황이다. */
    private static RelevanceScorer rejectingSearchScorer() {
        return new RelevanceScorer(null, null, null) {
            @Override
            public Map<String, Double> scoreAll(List<Article> candidates) {
                return candidates.stream().collect(
                        java.util.stream.Collectors.toMap(Article::link, a -> 1.0, (x, y) -> x));
            }

            @Override
            public Map<String, Double> scoreAll(List<Article> candidates, String query) {
                return candidates.stream().collect(
                        java.util.stream.Collectors.toMap(Article::link, a -> 0.0, (x, y) -> x));
            }
        };
    }

    @Test
    @DisplayName("피드가 전부 죽으면 「찾지 못했다」가 아니라 장애다 — 검색어가 있든 없든 /news가 「잠시 후 다시」로 답한다")
    void signalsAnOutageWhenEveryFeedFails() {
        NewsService service = service(Map.of(), EnumSet.allOf(NewsSource.class));

        assertThatThrownBy(service::fetchAll)
                .as("/news {검색어} — 긁은 것이 없어 무엇과도 안 걸린다")
                .isInstanceOf(NewsFacade.Unavailable.class);
        assertThatThrownBy(service::digest)
                .as("/news — 브리핑도 이 경로라 통째로 빠질 뿐 잡 밖으로 새지 않는다(DailyDigestJob.section)")
                .isInstanceOf(NewsFacade.Unavailable.class);
    }

    @Test
    @DisplayName("피드 일부만 죽으면 긁은 것으로 답한다 — 한 매체 장애가 답을 막지 않는다")
    void answersWithWhatWasFetchedWhenSomeFeedsFail() {
        Set<NewsSource> down = EnumSet.allOf(NewsSource.class);
        down.remove(NewsSource.CNBC);
        NewsService service = service(Map.of(
                NewsSource.CNBC, List.of(article(NewsSource.CNBC, "Fed signals rate cut", 0))), down);

        assertThat(service.search(groups("rate"), null, service.fetchAll())).hasSize(1);
        assertThat(service.digest()).hasSize(1);
    }

    @Test
    @DisplayName("피드가 답했는데 걸린 것이 없으면 장애가 아니다 — 빈 결과(「찾지 못했습니다」)다")
    void answeredButEmptyFeedsAreNotAnOutage() {
        NewsService service = service(Map.of());

        assertThat(service.fetchAll()).isEmpty();
        assertThat(service.digest()).isEmpty();
    }

    @Test
    @DisplayName("피드 순위 점수는 그 매체 피드 전체에서 잰다 — 혼자 살아남은 2위 기사가 꼴찌 점수를 받지 않는다")
    void scoresFeedRankAgainstTheWholeFeed() {
        // BBC 열 건 중 2위만 창 안이고, CNBC는 스무 건 중 꼴찌만 창 안이다
        List<Article> bbc = new java.util.ArrayList<>();
        List<Article> cnbc = new java.util.ArrayList<>();
        for (int rank = 0; rank < 10; rank++) {
            bbc.add(aged(NewsSource.BBC, "Rate story B" + rank, rank, rank == 1 ? Duration.ZERO : Duration.ofHours(30)));
        }
        for (int rank = 0; rank < 20; rank++) {
            cnbc.add(aged(NewsSource.CNBC, "Rate story C" + rank, rank, rank == 19 ? Duration.ZERO : Duration.ofHours(30)));
        }
        NewsService service = service(Map.of(NewsSource.BBC, bbc, NewsSource.CNBC, cnbc));

        for (List<ScoredArticle> ranked : List.of(service.digest(),
                service.search(groups("rate"), "금리", service.fetchAll()))) {
            assertThat(ranked).extracting(scored -> scored.article().source())
                    .containsExactly(NewsSource.BBC, NewsSource.CNBC);
            assertThat(ranked.get(0).breakdown().feedRank()).isCloseTo(1 - 1 / 9.0, within(1e-9));
            assertThat(ranked.get(1).breakdown().feedRank()).isZero();
        }
    }

    /** 표현마다 1항목 묶음 — 재테크 사전이 이 모양이다. */
    private static List<KeywordGroup> groups(String... terms) {
        return Arrays.stream(terms).map(KeywordGroup::of).toList();
    }

    private static NewsService service(Map<NewsSource, List<Article>> bySource) {
        return service(bySource, passAll());
    }

    /** {@code down}의 매체는 수집에 실패한다({@link ArticleFeed.Unavailable}). */
    private static NewsService service(Map<NewsSource, List<Article>> bySource, Set<NewsSource> down) {
        return service(new StubFetcher(bySource, down), passAll(), new StubBuzzClient());
    }

    private static NewsService service(Map<NewsSource, List<Article>> bySource, RelevanceScorer relevance) {
        return service(bySource, relevance, new StubBuzzClient());
    }

    private static NewsService service(Map<NewsSource, List<Article>> bySource, RelevanceScorer relevance,
                                       StubBuzzClient buzz) {
        return service(new StubFetcher(bySource, Set.of()), relevance, buzz);
    }

    private static NewsService service(StubFetcher fetcher, RelevanceScorer relevance, StubBuzzClient buzz) {
        return new NewsService(
                fetcher,
                buzz,
                new PopularityScorer(new RankingWeights(0.35, 0.25, 0.25, 0.15), Duration.ofHours(6)),
                relevance,
                CLOCK,
                TestProperties.builder()
                        .newsWindow(WINDOW)
                        .llmCandidates(8)
                        .relevanceThreshold(RELEVANCE_THRESHOLD)
                        .searchResults(SEARCH_RESULTS)
                        .cryptoResults(CRYPTO_RESULTS)
                        .economyResults(ECONOMY_RESULTS)
                        .build());
    }

    /**
     * 모든 후보를 통과시킨다 — LLM 대신 결정적으로 동작한다.
     *
     * <p>거르는 일은 {@code rejectingSearchScorer}가 한다. 이 클래스의 관심사는 "수집 → 후보 좁히기 → 임계값 → 랭킹" 흐름이지 채점 방식이 아니다.
     * 실제 LLM 경로는 {@code RelevanceScorerTest}가 따로 본다.
     */
    private static RelevanceScorer passAll() {
        return new RelevanceScorer(null, null, null) {
            @Override
            public Map<String, Double> scoreAll(List<Article> candidates) {
                return candidates.stream().collect(java.util.stream.Collectors.toMap(
                        Article::link, article -> 1.0, (x, y) -> x));
            }

            @Override
            public Map<String, Double> scoreAll(List<Article> candidates, String query) {
                return scoreAll(candidates);
            }
        };
    }

    private static Article article(NewsSource source, String title, int feedRank) {
        return new Article(source, title, null,
                "https://example.com/" + source + "/" + title.hashCode(), NOW, feedRank);
    }

    /** 발행된 지 {@code age}만큼 지난 기사 — 창 경계를 재는 데 쓴다. */
    private static Article aged(NewsSource source, String title, int feedRank, Duration age) {
        return new Article(source, title, null,
                "https://example.com/" + source + "/" + title.hashCode(),
                NOW.minus(age), feedRank);
    }

    /** 발행 시각이 지금보다 {@code ahead}만큼 앞선 기사 — 시간대가 틀린 피드를 흉내 낸다. */
    private static Article ahead(NewsSource source, String title, int feedRank, Duration ahead) {
        return new Article(source, title, null,
                "https://example.com/" + source + "/" + title.hashCode(),
                NOW.plus(ahead), feedRank);
    }

    /** 실제 HTTP 없이 소스별 결과를 정해 준다. */
    private static final class StubFetcher extends FeedFetcher {
        private final Map<NewsSource, List<Article>> bySource;
        private final Set<NewsSource> down;

        private StubFetcher(Map<NewsSource, List<Article>> bySource, Set<NewsSource> down) {
            super(RestClient.builder(),
                    TestProperties.builder()
                            .feeds(new EnumMap<NewsSource, Feed>(NewsSource.class))
                            .weights(new RankingWeights(1, 1, 1, 1))
                            .recencyHalfLife(Duration.ofHours(6))
                            .build(),
                    CircuitBreakerRegistry.ofDefaults(),
                    TestRetries.registry(),
                    List.of());
            this.bySource = bySource;
            this.down = down;
        }

        @Override
        public List<Article> fetch(NewsSource source) {
            if (down.contains(source)) {
                throw new ArticleFeed.Unavailable(source, new IllegalStateException("HTTP 503"));
            }
            return bySource.getOrDefault(source, List.of());
        }
    }

    /**
     * HN을 타지 않는다 — buzz가 0이어도 랭킹이 성립하는지 함께 확인하는 셈이다.
     * 무엇을 몇 번 물었는지는 남긴다 — 매체마다 따로 물으면 한 도메인을 겹쳐 두 번 묻는다.
     */
    private static final class StubBuzzClient extends HackerNewsBuzzClient {
        private final List<List<Article>> asked = new java.util.concurrent.CopyOnWriteArrayList<>();

        private StubBuzzClient() {
            super(new HackerNewsApi(RestClient.builder(), TestProperties.offline()),
                    TestProperties.offline());
        }

        @Override
        public Map<String, Integer> buzzByLink(List<Article> articles, Instant now) {
            asked.add(List.copyOf(articles));
            return Map.of();
        }
    }
}
