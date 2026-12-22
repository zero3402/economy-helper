package io.saiden.economyhelper.news.adapter.out.feed;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.saiden.economyhelper.config.EconomyHelperProperties.Feed;
import io.saiden.economyhelper.config.EconomyHelperProperties;
import io.saiden.economyhelper.news.application.port.out.ArticleFeed;
import io.saiden.economyhelper.news.domain.Article;
import io.saiden.economyhelper.news.domain.FeedType;
import io.saiden.economyhelper.news.domain.NewsSource;
import io.saiden.economyhelper.news.domain.RankingWeights;
import io.saiden.economyhelper.testsupport.TestFixtures;
import io.saiden.economyhelper.testsupport.TestProperties;
import io.saiden.economyhelper.testsupport.TestRetries;
import io.saiden.economyhelper.testsupport.WireMockTest;
import java.io.IOException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/**
 * 수집의 장애 격리를 고정한다 — 여기가 "한 매체가 죽어도 나머지는 발송된다"의 실제 지점이다.
 *
 * <p>WireMock으로 매체를 흉내 내므로 외부 네트워크를 타지 않는다.
 */
class FeedFetcherTest extends WireMockTest {

    @Test
    @DisplayName("정상 응답이면 파싱해서 돌려준다")
    void parsesSuccessfulResponse() throws IOException {
        stubFeed("/cnbc", 200, fixture("cnbc.xml"));

        List<Article> articles = fetcher(Map.of(
                NewsSource.CNBC, feed("/cnbc", FeedType.RSS)))
                .fetch(NewsSource.CNBC);

        // 건수는 RssFeedClientTest가 본다 — 여기서는 수집이 값을 돌려준다는 것만 본다
        assertThat(articles).isNotEmpty();
    }

    @Test
    @DisplayName("자기 이름을 대고 요청한다 — 브라우저인 척하지도, UA를 비우지도 않는다")
    void identifiesItselfWithoutPretendingToBeABrowser() throws IOException {
        stubFeed("/cnbc", 200, fixture("cnbc.xml"));

        fetcher(Map.of(NewsSource.CNBC, feed("/cnbc", FeedType.RSS))).fetch(NewsSource.CNBC);

        // UA를 아예 안 보내면 야후가 자바 기본값을 429로 막는다. 그렇다고 크롬을 흉내 낼
        // 이유는 없다 — 이 단언이 그 둘 사이를 고정한다
        server.verify(getRequestedFor(urlPathEqualTo("/cnbc"))
                .withHeader("User-Agent", equalTo("economy-helper/1.0")));
    }

    @Test
    @DisplayName("그 매체 피드에서 그 매체 기사만 남긴다 — 피드가 실어 온 남의 기사는 뺀다")
    void keepsOnlyTheOutletsOwnArticles() throws IOException {
        // 옛 Yahoo 피드(2026-08-14 실측)는 48건 중 8건이 wsj.com·investors.com이었다(둘 다 페이월)
        stubFeed("/guardian", 200, feedOf(
                item("https://www.theguardian.com/business/a", "Thu, 14 Aug 2026 07:00:00 GMT"),
                item("https://www.wsj.com/articles/b", "Thu, 14 Aug 2026 07:00:00 GMT"),
                item("https://www.investors.com/news/c", "Thu, 14 Aug 2026 07:00:00 GMT")));

        List<Article> articles = fetcher(Map.of(
                NewsSource.GUARDIAN, feed("/guardian", FeedType.RSS)))
                .fetch(NewsSource.GUARDIAN);

        assertThat(articles).extracting(Article::link)
                .containsExactly("https://www.theguardian.com/business/a");
    }

    @Test
    @DisplayName("403이면 빈 리스트가 아니라 수집 실패다 — 빈 리스트는 「기사가 없다」라서, 매체가 전부 죽은 날 /news가 「찾지 못했습니다」가 된다")
    void signalsFailureOnForbidden() {
        stubFeed("/blocked", 403, "<html>Access Denied</html>");

        FeedFetcher fetcher = fetcher(Map.of(NewsSource.GUARDIAN, feed("/blocked", FeedType.RSS)));

        // 건너뛰고 나머지 매체로 답하는 것은 NewsService의 몫이다(NewsServiceTest)
        assertThatThrownBy(() -> fetcher.fetch(NewsSource.GUARDIAN))
                .isInstanceOf(ArticleFeed.Unavailable.class);
    }

    @Test
    @DisplayName("응답이 RSS가 아니어도 수집 실패다")
    void signalsFailureOnGarbageBody() {
        stubFeed("/garbage", 200, "이건 XML이 아닙니다");

        FeedFetcher fetcher = fetcher(Map.of(NewsSource.BBC, feed("/garbage", FeedType.RSS)));

        assertThatThrownBy(() -> fetcher.fetch(NewsSource.BBC))
                .isInstanceOf(ArticleFeed.Unavailable.class);
    }

    @Test
    @DisplayName("설정에 없는 매체는 빈 목록이 아니라 수집 실패다 — 빈 목록은 「기사가 없다」라서 설정 누락이 조용히 묻힌다")
    void signalsFailureWhenSourceNotConfigured() {
        assertThatThrownBy(() -> fetcher(Map.of()).fetch(NewsSource.DW))
                .isInstanceOf(ArticleFeed.Unavailable.class)
                .hasMessageContaining("DW")
                .hasMessageContaining("설정");
    }

    @Test
    @DisplayName("서킷브레이커가 소스별로 따로 열린다 — 한 매체 장애가 다른 매체를 끊지 않는다")
    void circuitBreakersAreIsolatedPerSource() throws IOException {
        stubFeed("/broken", 500, "boom");
        stubFeed("/healthy", 200, fixture("cnbc.xml"));

        // 기본 설정은 minimumNumberOfCalls=100이라 몇 번 호출로는 브레이커가 평가조차 되지 않는다.
        // 테스트에서 관측 가능하도록 창을 좁힌다.
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(
                CircuitBreakerConfig.custom()
                        .slidingWindowSize(5)
                        .minimumNumberOfCalls(5)
                        .failureRateThreshold(50)
                        .waitDurationInOpenState(Duration.ofMinutes(5))
                        .build());

        FeedFetcher fetcher = fetcher(Map.of(
                NewsSource.GUARDIAN, feed("/broken", FeedType.RSS),
                NewsSource.CNBC, feed("/healthy", FeedType.RSS)), registry);

        // 고장난 매체를 반복 호출해 그쪽 브레이커를 연다
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> fetcher.fetch(NewsSource.GUARDIAN))
                    .isInstanceOf(ArticleFeed.Unavailable.class);
        }

        assertThat(fetcher.fetch(NewsSource.CNBC))
                .as("한 매체 브레이커가 열려도 다른 매체는 그대로 수집돼야 한다")
                .isNotEmpty();
        assertThat(registry.circuitBreaker("feed-GUARDIAN").getState())
                .isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(registry.circuitBreaker("feed-CNBC").getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("CoinDesk 피드를 읽는다 — 코인 다섯 자리를 채우려고 붙인 매체다")
    void parsesCoinDeskFeed() {
        stubFeed("/coindesk", 200, fixture("coindesk.xml"));

        List<Article> articles = fetcher(Map.of(
                NewsSource.COINDESK, feed("/coindesk", FeedType.RSS)))
                .fetch(NewsSource.COINDESK);

        assertThat(articles).hasSize(4);
        assertThat(articles).allSatisfy(article ->
                assertThat(article.link()).contains("coindesk.com"));
        // 요약문이 처음부터 평문이다 — 번역 입력으로 그대로 쓸 수 있다
        assertThat(articles).allSatisfy(article ->
                assertThat(article.description()).isNotBlank());
    }

    @Test
    @DisplayName("The Block · Decrypt 피드를 읽는다 — 코인 다섯 자리를 채우는 매체다")
    void fetchesTheBlockAndDecryptFeeds() {
        stubFeed("/theblock", 200, fixture("theblock.xml"));
        stubFeed("/decrypt", 200, fixture("decrypt.xml"));
        FeedFetcher fetcher = fetcher(Map.of(
                NewsSource.THE_BLOCK, feed("/theblock", FeedType.RSS),
                NewsSource.DECRYPT, feed("/decrypt", FeedType.RSS)));

        assertThat(fetcher.fetch(NewsSource.THE_BLOCK)).isNotEmpty()
                .allSatisfy(article -> assertThat(article.link()).contains("theblock.co"));
        assertThat(fetcher.fetch(NewsSource.DECRYPT)).isNotEmpty()
                .allSatisfy(article -> assertThat(article.link()).contains("decrypt.co"));
    }

    private static String feedOf(String... items) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?><rss version=\"2.0\"><channel>"
                + "<title>t</title><link>https://x</link>" + String.join("", items) + "</channel></rss>";
    }

    private static String item(String link, String pubDate) {
        return "<item><title>제목</title><link>" + link + "</link><pubDate>" + pubDate + "</pubDate></item>";
    }

    private void stubFeed(String path, int status, String body) {
        server.stubFor(get(urlPathEqualTo(path)).willReturn(
                aResponse().withStatus(status)
                        .withHeader("Content-Type", "application/xml; charset=utf-8")
                        .withBody(body)));
    }

    private Feed feed(String path, FeedType type) {
        return new Feed(server.baseUrl() + path, type);
    }

    private FeedFetcher fetcher(Map<NewsSource, Feed> feeds) {
        return fetcher(feeds, CircuitBreakerRegistry.ofDefaults());
    }

    private EconomyHelperProperties properties(Map<NewsSource, Feed> feeds) {
        Map<NewsSource, Feed> copy = new EnumMap<>(NewsSource.class);
        copy.putAll(feeds);
        // 수집은 digest·캐시TTL·날씨·market 설정을 쓰지 않는다 — 안 채우는 것이 그 사실의 표현이다
        return TestProperties.builder()
                .feeds(copy)
                .weights(new RankingWeights(0.35, 0.25, 0.25, 0.15))
                .recencyHalfLife(Duration.ofHours(6))
                .build();  // market 설정(KIS 지수 표)도 마찬가지
    }

    private FeedFetcher fetcher(Map<NewsSource, Feed> feeds, CircuitBreakerRegistry registry) {
        return new FeedFetcher(
                RestClient.builder(),
                properties(feeds),
                registry,
                TestRetries.registry(),
                List.of(new RssFeedClient(), new GoogleNewsFeedClient()));
    }

    private static String fixture(String name) {
        return TestFixtures.text("fixtures/" + name);
    }
}
