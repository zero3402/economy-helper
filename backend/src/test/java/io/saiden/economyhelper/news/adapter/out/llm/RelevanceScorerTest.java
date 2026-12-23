package io.saiden.economyhelper.news.adapter.out.llm;

import static org.assertj.core.api.Assertions.assertThat;

import io.saiden.economyhelper.infrastructure.llm.GeminiApi;
import io.saiden.economyhelper.news.domain.Article;
import io.saiden.economyhelper.news.domain.NewsSource;
import io.saiden.economyhelper.testsupport.TestProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 두 가지가 요점이다.
 *
 * <ol>
 *   <li><b>호출을 한 번으로 묶는다</b> — 기사마다 물으면 무료 티어를 태운다
 *   <li><b>실패해도 발송을 막지 않는다</b> — 전부 통과시킨다
 * </ol>
 */
class RelevanceScorerTest {

    private static final Instant NOW = Instant.parse("2026-08-12T00:00:00Z");
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private final MemoryCache caches = new MemoryCache();

    private static Article article(int rank, String title) {
        return new Article(NewsSource.CNBC, title, "본문", "https://example.com/" + rank, NOW, rank);
    }

    private static final List<Article> CANDIDATES = List.of(
            article(0, "Fed signals caution on rate cuts"),
            article(1, "Airport queues double after new EU border checks"),
            article(2, "Dollar strength pressures emerging markets"));

    @Test
    @DisplayName("후보 전체를 한 번의 호출로 채점한다 — 기사마다 물으면 무료 티어를 태운다")
    void scoresWholeBatchInOneCall() {
        RecordingApi api = new RecordingApi("{\"scores\":{\"1\":0.95,\"2\":0.1,\"3\":0.8}}");

        Map<String, Double> scores = new RelevanceScorer(api, MAPPER, caches).scoreAll(CANDIDATES);

        assertThat(api.calls).hasValue(1);
        assertThat(scores).hasSize(3);
        assertThat(scores.get("https://example.com/0")).isEqualTo(0.95);
        assertThat(scores.get("https://example.com/1")).isEqualTo(0.1);
    }

    @Test
    @DisplayName("번호로 짝을 맞춘다 — 어긋나면 엉뚱한 기사가 1위가 된다")
    void mapsScoresByNumber() {
        RecordingApi api = new RecordingApi("{\"scores\":{\"1\":0.1,\"2\":0.2,\"3\":0.9}}");

        Map<String, Double> scores = new RelevanceScorer(api, MAPPER, caches).scoreAll(CANDIDATES);

        assertThat(scores.get("https://example.com/2")).isEqualTo(0.9);
    }

    @Test
    @DisplayName("객체를 배열로 감싸 온 답도 읽는다 — Gemini가 가끔 [{…}]로 주고, 못 읽으면 전부 통과가 된다")
    void readsAnAnswerWrappedInAnArray() {
        RecordingApi api = new RecordingApi("[{\"scores\":{\"1\":0.95,\"2\":0.1,\"3\":0.8}}]");

        Map<String, Double> scores = new RelevanceScorer(api, MAPPER, caches).scoreAll(CANDIDATES);

        assertThat(scores.get("https://example.com/1")).isEqualTo(0.1);
    }

    @Test
    @DisplayName("점수가 빠진 기사만 뺀다 — 하나 빠졌다고 전부 통과시키면 무관한 기사가 쏟아진다")
    void dropsOnlyTheArticleWithoutAScore() {
        RecordingApi api = new RecordingApi("{\"scores\":{\"1\":0.9,\"3\":0.8,\"4\":1.0}}");   // 2번이 없고 4번은 없는 기사다

        Map<String, Double> scores = new RelevanceScorer(api, MAPPER, caches).scoreAll(CANDIDATES);

        assertThat(scores).containsOnly(
                Map.entry("https://example.com/0", 0.9),
                Map.entry("https://example.com/2", 0.8));
    }

    @Test
    @DisplayName("절반도 채점하지 못한 답은 고장이다 — 믿으면 브리핑이 거의 빈다")
    void fallsBackWhenMostScoresAreMissing() {
        RecordingApi api = new RecordingApi("{\"scores\":{\"1\":0.9}}");

        Map<String, Double> scores = new RelevanceScorer(api, MAPPER, caches).scoreAll(CANDIDATES);

        assertThat(scores).as("받은 점수는 그대로 두고 모르는 기사만 통과시킨다").containsOnly(
                Map.entry("https://example.com/0", 0.9), Map.entry("https://example.com/1", 1.0),
                Map.entry("https://example.com/2", 1.0));
        assertThat(caches.stored).as("받은 진짜 점수 하나만 담는다 — 대체값은 담지 않는다").hasSize(1);
    }

    @Test
    @DisplayName("Gemini가 죽으면 전부 통과시킨다 — 브리핑이 통째로 비는 것보다 낫다")
    void passesAllWhenLlmFails() {
        GeminiApi exploding = new RecordingApi(null) {
            @Override
            public String generate(String prompt) {
                throw new IllegalStateException("서킷브레이커 열림");
            }
        };

        Map<String, Double> scores = new RelevanceScorer(exploding, MAPPER, caches).scoreAll(CANDIDATES);

        // 임계값(0.4)을 넘겨 발송이 멈추지 않아야 한다
        assertThat(scores).hasSize(3).allSatisfy((link, score) -> assertThat(score).isEqualTo(1.0));
        assertThat(caches.stored).as("대체값은 담지 않는다 — 담으면 7일 동안 관련도 검사가 꺼진다").isEmpty();
    }

    @Test
    @DisplayName("이미 채점한 기사는 다시 묻지 않는다 — 새로 뜬 기사만 묻고, 다 있으면 부르지 않는다")
    void asksOnlyForArticlesNotScoredYet() {
        RecordingApi first = new RecordingApi("{\"scores\":{\"1\":0.95,\"2\":0.1}}");
        new RelevanceScorer(first, MAPPER, caches).scoreAll(CANDIDATES.subList(0, 2));

        RecordingApi second = new RecordingApi("{\"scores\":{\"1\":0.8}}");
        RelevanceScorer scorer = new RelevanceScorer(second, MAPPER, caches);

        assertThat(scorer.scoreAll(CANDIDATES)).containsOnly(
                Map.entry("https://example.com/0", 0.95),
                Map.entry("https://example.com/1", 0.1),
                Map.entry("https://example.com/2", 0.8));
        assertThat(second.lastPrompt).contains("1. Dollar strength").doesNotContain("Fed signals");

        scorer.scoreAll(CANDIDATES);
        assertThat(second.calls).as("두 번째는 전부 캐시에 있다").hasValue(1);
    }

    @Test
    @DisplayName("Gemini가 죽어도 절반 이상 채점돼 있으면 그 점수로 거른다 — 새 기사만 빠진다")
    void keepsKnownScoresWhenTheLlmFails() {
        new RelevanceScorer(new RecordingApi("{\"scores\":{\"1\":0.95,\"2\":0.1}}"), MAPPER, caches)
                .scoreAll(CANDIDATES.subList(0, 2));

        assertThat(new RelevanceScorer(new RecordingApi("고장"), MAPPER, caches).scoreAll(CANDIDATES))
                .containsOnly(Map.entry("https://example.com/0", 0.95), Map.entry("https://example.com/1", 0.1));
    }

    @Test
    @DisplayName("Gemini가 죽어 통과시킬 때도 무관하다고 채점된 기사는 살아나지 않는다")
    void keepsAKnownLowScoreWhenPassingTheRest() {
        new RelevanceScorer(new RecordingApi("{\"scores\":{\"1\":0.1}}"), MAPPER, caches)
                .scoreAll(CANDIDATES.subList(0, 1));

        assertThat(new RelevanceScorer(new RecordingApi("고장"), MAPPER, caches).scoreAll(CANDIDATES))
                .containsEntry("https://example.com/0", 0.1)
                .containsEntry("https://example.com/2", 1.0);
    }

    @Test
    @DisplayName("같은 링크라도 제목이 바뀌면 다시 묻는다 — 채점한 것은 제목이라 옛 점수를 새 제목에 달면 틀린 값이다")
    void asksAgainWhenTheTitleChanges() {
        RecordingApi api = new RecordingApi("{\"scores\":{\"1\":0.5}}");
        RelevanceScorer scorer = new RelevanceScorer(api, MAPPER, caches);

        scorer.scoreAll(List.of(article(1, "Airport queues double")));
        scorer.scoreAll(List.of(article(1, "Airport queues ease")));

        assertThat(api.calls).hasValue(2);
    }

    @Test
    @DisplayName("검색 점수는 검색어의 대소문자·공백만 접어 나눠 쓴다 — 기호는 지키고(S&P ≠ SP) 재테크 점수와 섞이지 않는다")
    void sharesSearchScoresOnlyForTheSameQuery() {
        RecordingApi api = new RecordingApi("{\"scores\":{\"1\":0.5}}");
        RelevanceScorer scorer = new RelevanceScorer(api, MAPPER, caches);
        List<Article> one = CANDIDATES.subList(0, 1);

        scorer.scoreAll(one, "S&P  Index");
        scorer.scoreAll(one, "s&p index");
        assertThat(api.calls).as("같은 검색어다").hasValue(1);

        scorer.scoreAll(one, "SP index");
        scorer.scoreAll(one);
        assertThat(api.calls).as("다른 검색어와 재테크 채점은 따로 묻는다").hasValue(3);
    }

    @Test
    @DisplayName("캐시는 한 번에 읽고 한 번에 쓴다 — 기사마다 다녀오면 후보 수만큼 Redis를 부른다")
    void readsAndWritesTheCacheOnce() {
        RecordingApi api = new RecordingApi("{\"scores\":{\"1\":0.95,\"2\":0.1,\"3\":0.8}}");

        new RelevanceScorer(api, MAPPER, caches).scoreAll(CANDIDATES);

        assertThat(caches.reads).isEqualTo(1);
        assertThat(caches.writes).isEqualTo(1);
        assertThat(caches.stored).hasSize(3);
    }

    @Test
    @DisplayName("응답이 JSON이 아니어도 폴백한다")
    void fallsBackOnGarbageResponse() {
        RecordingApi api = new RecordingApi("죄송합니다, 채점할 수 없습니다");

        assertThat(new RelevanceScorer(api, MAPPER, caches).scoreAll(CANDIDATES))
                .hasSize(3);
    }

    @Test
    @DisplayName("0~1을 벗어난 값은 잘라낸다 — 가중 합이 망가지면 안 된다")
    void clampsOutOfRangeScores() {
        RecordingApi api = new RecordingApi("{\"scores\":{\"1\":1.7,\"2\":-0.5,\"3\":0.5}}");

        Map<String, Double> scores = new RelevanceScorer(api, MAPPER, caches).scoreAll(CANDIDATES);

        assertThat(scores.get("https://example.com/0")).isEqualTo(1.0);
        assertThat(scores.get("https://example.com/1")).isEqualTo(0.0);
    }

    @Test
    @DisplayName("후보가 없으면 호출하지 않는다")
    void skipsCallWhenNoCandidates() {
        RecordingApi api = new RecordingApi("{\"scores\":{}}");

        assertThat(new RelevanceScorer(api, MAPPER, caches).scoreAll(List.of())).isEmpty();
        assertThat(api.calls).hasValue(0);
    }

    /** Redis 대신 맵에 담고 왕복 횟수를 센다. 진짜 Redis는 {@link RelevanceCacheTest}가 본다. */
    private static class MemoryCache extends RelevanceCache {
        private final Map<String, Double> stored = new HashMap<>();
        private int reads;
        private int writes;

        MemoryCache() {
            super(null, TestProperties.builder().cacheTtl(TestProperties.everyTtl(Duration.ofDays(7))).build());
        }

        @Override
        Map<String, Double> findAll(List<String> keys) {
            reads++;
            Map<String, Double> found = new HashMap<>(stored);
            found.keySet().retainAll(keys);
            return found;
        }

        @Override
        void putAll(Map<String, Double> scores) {
            writes++;
            stored.putAll(scores);
        }
    }

    /** 호출 횟수와 마지막 프롬프트를 기록한다. */
    private static class RecordingApi extends GeminiApi {
        private final String response;
        private final AtomicInteger calls = new AtomicInteger();
        private String lastPrompt;

        RecordingApi(String response) {
            super(RestClient.builder(), TestProperties.offline());
            this.response = response;
        }

        @Override
        public String generate(String prompt) {
            calls.incrementAndGet();
            lastPrompt = prompt;
            return response;
        }
    }
}
