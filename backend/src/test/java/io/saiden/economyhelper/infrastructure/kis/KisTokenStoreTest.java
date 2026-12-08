package io.saiden.economyhelper.infrastructure.kis;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.matching.MatchResult;
import io.saiden.economyhelper.config.EconomyHelperProperties;
import io.saiden.economyhelper.testsupport.TestProperties;
import io.saiden.economyhelper.testsupport.WireMockTest;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.web.client.RestClient;

/**
 * 토큰 재사용이 <b>지켜지는지</b>를 못 박는다.
 *
 * <p>여기가 깨지면 조용히 넘어가지 않는다 — KIS는 <b>1분에 한 번만</b> 발급하고
 * <b>발급마다 계정주에게 알림톡을 보낸다.</b> 요청마다 발급하면 차단되고 사용자 휴대폰이 울린다.
 *
 * <p>{@code redis}에 {@code null}을 넣어 <b>Redis가 죽은 상황</b>을 만든다. 그때도 프로세스
 * 사본으로 돌아야 한다 — 발급이 비싸서 {@code FmpQuotaGuard}와 반대 방향으로 판단한 자리다.
 */
@WireMockTest.WireMockOptions(http2PlainDisabled = true)
class KisTokenStoreTest extends WireMockTest {

    private static final String PATH = "/oauth2/tokenP";
    /** KST 2026-08-18 17:00. */
    private static final Instant NOW = Instant.parse("2026-08-18T08:00:00Z");

    private void stub(String body) {
        server.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    /** Redis 없이(널) 만든다 — 그 경로가 실제로 도는지가 이 클래스의 요점이다. */
    @Test
    @DisplayName("발급 본문의 앱시크릿에서 개행을 뗀다 — 안 떼면 403 EGW00105이고 진단이 어긋난다")
    void trimsCredentialsBeforeIssuing() {
        // ⚠️ EGW00105는 키가 틀린 것이 아닐 수 있다 — 붙여 넣은 값에 개행이 붙으면
        //    환율·국내 주식·미국 주식의 1순위가 한꺼번에 죽는다
        server.stubFor(post(urlPathEqualTo("/oauth2/tokenP")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("{\"access_token\":\"" + KisFixtures.TOKEN
                        + "\",\"access_token_token_expired\":\"2026-08-26 12:00:00\"}")));

        new KisTokenStore(RestClient.builder(), credentials("key\n", "secret  \n"),
                null, Clock.fixed(NOW, ZoneOffset.UTC), KisFixtures.unpaced()).token();

        server.verify(postRequestedFor(urlPathEqualTo("/oauth2/tokenP"))
                .withRequestBody(WireMock.matchingJsonPath("$.appkey", WireMock.equalTo("key")))
                .withRequestBody(WireMock.matchingJsonPath("$.appsecret", WireMock.equalTo("secret"))));
    }

    private KisTokenStore store(Instant now) {
        return new KisTokenStore(RestClient.builder(), credentials("key", "secret"),
                null, Clock.fixed(now, ZoneOffset.UTC), KisFixtures.unpaced());
    }

    private KisTokenStore store(Instant now, FakeRedis redis) {
        return new KisTokenStore(RestClient.builder(), credentials("key", "secret"),
                redis.template(), Clock.fixed(now, ZoneOffset.UTC), KisFixtures.unpaced());
    }

    /**
     * 맵 하나짜리 Redis. <b>TTL은 재현하지 않는다</b> — 이 클래스가 보는 것은 "무엇이
     * 들어가고 무엇이 지워지는가"이고, 만료는 시계를 앞으로 돌려 확인한다.
     *
     * <p>{@code ValueOperations}는 메서드가 수십 개인데 우리가 쓰는 것은 셋이다. 그래서
     * 프록시로 그 셋만 답한다 — 나머지를 손으로 구현하면 읽을 것만 늘고 뜻이 흐려진다.
     */
    private static final class FakeRedis {

        private final java.util.Map<String, String> values = new java.util.concurrent.ConcurrentHashMap<>();

        @SuppressWarnings("unchecked")
        StringRedisTemplate template() {
            ValueOperations<String, String> ops = (ValueOperations<String, String>) Proxy
                    .newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[] {ValueOperations.class}, (proxy, method, args) ->
                            switch (method.getName()) {
                                case "get" -> values.get((String) args[0]);
                                case "set" -> {
                                    values.put((String) args[0], (String) args[1]);
                                    yield null;
                                }
                                case "setIfAbsent" ->
                                        values.putIfAbsent((String) args[0], (String) args[1]) == null;
                                default -> throw new UnsupportedOperationException(method.getName());
                            });
            return new StringRedisTemplate() {
                @Override
                public ValueOperations<String, String> opsForValue() {
                    return ops;
                }

                @Override
                public Boolean delete(String key) {
                    return values.remove(key) != null;
                }

                /** 쓰는 스크립트는 「값이 같을 때만 지운다」 하나뿐이다 — 그것만 흉내 낸다. */
                @Override
                @SuppressWarnings("unchecked")
                public <T> T execute(org.springframework.data.redis.core.script.RedisScript<T> script,
                                     java.util.List<String> keys, Object... args) {
                    return (T) (Long) (values.remove(keys.get(0), args[0]) ? 1L : 0L);
                }
            };
        }
    }

    @Test
    @DisplayName("만료가 이미 지난 토큰은 담지 않고 던진다 — 담으면 호출마다 발급을 시도한다")
    void refusesATokenThatIsAlreadyExpired() {
        // 실측(2026-08-19): 죽은 토큰을 돌려줄 때 응답의 만료 시각이 요청 시각보다 20분
        // 일렀다. 그대로 담으면 usableAt()이 즉시 거짓이 되어 호출마다 발급을 시도하고,
        // 그건 1분 1회 제한을 우리 손으로 어기는 길이다 — 알림톡도 그만큼 간다
        stub("""
                {"access_token":"tok-dead","access_token_token_expired":"2026-08-18 16:40:00"}
                """);

        assertThatThrownBy(() -> store(NOW).token())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("이미 만료된 토큰");
    }

    @Test
    @DisplayName("무효로 확인된 토큰을 버리면 6시간 동안 발급하지 않는다 — 앞당겨도 같은 죽은 토큰이 온다")
    void doesNotReissueInsideTheSameTokenWindow() {
        FakeRedis redis = new FakeRedis();
        stub("""
                {"access_token":"tok-1","access_token_token_expired":"2026-08-19 16:56:34"}
                """);
        KisTokenStore store = store(NOW, redis);
        assertThat(store.token()).isEqualTo("tok-1");

        store.invalidate("tok-1");

        // 발급을 다시 시도하지 않고 던져야 상위 서비스가 다음 출처로 넘어간다
        assertThatThrownBy(store::token)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("무효로 확인돼");
        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));
        assertThat(redis.values).doesNotContainKey("kis:token");
    }

    @Test
    @DisplayName("발급이 도장을 찍은 뒤에는 다시 발급하지 않는다 — 락 밖 검사만으로는 둘이 함께 통과한다")
    void neverIssuesTwiceAfterTheWindowWasStamped() {
        // ⚠️ 이것이 락 안에서 쿨다운을 다시 보는 이유다. token()의 검사는 락 **밖**이라,
        //    둘이 함께 통과한 뒤 첫 번째가 발급에 실패하며 도장을 찍어도 두 번째는 그것을
        //    못 본 채 락을 잡는다. 그러면 몇 초 사이에 발급이 두 번 나가 1분 1회 제한을
        //    지키려고 만든 이 설계가 스스로 그것을 어긴다 — 알림톡도 그만큼 간다
        FakeRedis redis = new FakeRedis();
        // 만료가 이미 지난 토큰: 첫 발급이 실패하면서 재발급 창을 세운다
        stub("""
                {"access_token":"tok-dead","access_token_token_expired":"2026-08-18 16:40:00"}
                """);

        assertThatThrownBy(() -> store(NOW, redis).token())
                .hasMessageContaining("이미 만료된 토큰");
        assertThat(redis.values).containsKey("kis:token:reissue-after");

        // 두 번째 호출 — 도장이 찍혔으므로 KIS를 부르지 않아야 한다
        assertThatThrownBy(() -> store(NOW, redis).token())
                .isInstanceOf(IllegalStateException.class);

        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("창이 지나면 스스로 낫는다 — 버려 둔 채로 굳지 않는다")
    void reissuesOnceTheWindowHasPassed() {
        FakeRedis redis = new FakeRedis();
        stub("""
                {"access_token":"tok-1","access_token_token_expired":"2026-08-19 16:56:34"}
                """);
        store(NOW, redis).token();
        store(NOW, redis).invalidate("tok-1");

        stub("""
                {"access_token":"tok-2","access_token_token_expired":"2026-08-20 16:56:34"}
                """);
        // 발급 6시간 뒤 — 이제 KIS가 새 토큰을 준다
        assertThat(store(NOW.plusSeconds(6 * 3600 + 1), redis).token()).isEqualTo("tok-2");
    }

    @Test
    @DisplayName("같은 죽은 토큰을 둘이 버려도 도장을 늦추지 않는다 — 두 번째가 지금+6시간으로 덮으면 KIS가 헛되이 막힌다")
    void aSecondInvalidationOfTheSameDeadTokenKeepsTheStamp() {
        // 동시에 EGW00121을 받은 두 요청이 차례로 버린다. 두 번째는 메모리도 Redis도 비어 있어
        // 발급 시각을 모른다 — 그때 「지금부터 6시간」으로 덮으면 발급 1시간 뒤의 무효가 7시간을 막는다
        FakeRedis redis = new FakeRedis();
        stub("""
                {"access_token":"tok-1","access_token_token_expired":"2026-08-19 16:56:34"}
                """);
        KisTokenStore store = store(NOW, redis);
        store.token();
        KisTokenStore later = store(NOW.plusSeconds(3600), redis);
        later.invalidate("tok-1");
        later.invalidate("tok-1");

        stub("""
                {"access_token":"tok-2","access_token_token_expired":"2026-08-20 16:56:34"}
                """);
        assertThat(store(NOW.plusSeconds(6 * 3600 + 1), redis).token()).isEqualTo("tok-2");
    }

    @Test
    @DisplayName("이미 갈아 끼운 토큰은 버리지 않는다 — 앞 토큰의 실패가 새 토큰을 지우면 6시간이 막힌다")
    void ignoresAFailureOfAnEarlierToken() {
        FakeRedis redis = new FakeRedis();
        redis.values.put("kis:token", "tok-2|" + NOW.plusSeconds(86400).getEpochSecond()
                + '|' + NOW.getEpochSecond());
        KisTokenStore store = store(NOW, redis);
        assertThat(store.token()).isEqualTo("tok-2");

        store.invalidate("tok-1");

        assertThat(store.token()).isEqualTo("tok-2");
        assertThat(redis.values).containsKey("kis:token").doesNotContainKey("kis:token:reissue-after");
    }

    @Test
    @DisplayName("메모리에 죽은 토큰을 든 인스턴스가 다른 인스턴스의 새 토큰을 Redis에서 지우지 않는다")
    void keepsAnotherInstancesNewTokenInRedis() {
        FakeRedis redis = new FakeRedis();
        long expiry = NOW.plusSeconds(86400).getEpochSecond();
        redis.values.put("kis:token", "tok-1|" + expiry + '|' + NOW.getEpochSecond());
        KisTokenStore stale = store(NOW, redis);
        assertThat(stale.token()).isEqualTo("tok-1");
        // 다른 인스턴스가 tok-1을 버리고 6시간 뒤 tok-2를 받아 두었다
        redis.values.put("kis:token", "tok-2|" + expiry + '|' + NOW.getEpochSecond());

        stale.invalidate("tok-1");

        assertThat(redis.values.get("kis:token")).startsWith("tok-2|");
        assertThat(redis.values).doesNotContainKey("kis:token:reissue-after");
        assertThat(stale.token()).as("메모리의 죽은 사본만 버리고 공유된 새 토큰을 쓴다").isEqualTo("tok-2");
    }

    @Test
    @DisplayName("Redis가 죽어도 버린 토큰의 재발급 시각을 기억한다 — 잊으면 호출마다 발급한다")
    void remembersTheReissueWindowWithoutRedis() {
        stub("""
                {"access_token":"tok-1","access_token_token_expired":"2026-08-19 16:56:34"}
                """);
        KisTokenStore store = store(NOW);
        store.token();

        store.invalidate("tok-1");

        assertThatThrownBy(store::token).hasMessageContaining("무효로 확인돼");
        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("Redis가 죽어도 만료 역전의 도장을 기억한다 — 잊으면 다음 호출이 곧바로 또 발급한다")
    void remembersTheExpiryInversionStampWithoutRedis() {
        stub("""
                {"access_token":"tok-dead","access_token_token_expired":"2026-08-18 16:40:00"}
                """);
        KisTokenStore store = store(NOW);

        assertThatThrownBy(store::token).hasMessageContaining("이미 만료된 토큰");
        assertThatThrownBy(store::token).isInstanceOf(IllegalStateException.class);

        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("Redis의 도장이 사라져도 프로세스 사본으로 막는다 — 둘 중 늦은 쪽을 믿는다")
    void trustsTheLaterOfLocalAndSharedStamps() {
        FakeRedis redis = new FakeRedis();
        stub("""
                {"access_token":"tok-1","access_token_token_expired":"2026-08-19 16:56:34"}
                """);
        KisTokenStore store = store(NOW, redis);
        store.token();
        store.invalidate("tok-1");
        // Redis가 재시작돼 도장이 날아갔다
        redis.values.clear();

        assertThatThrownBy(store::token).hasMessageContaining("무효로 확인돼");
        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("두 칸짜리 옛 캐시 형식을 그대로 읽는다 — 못 읽으면 배포 순간 멀쩡한 토큰을 버린다")
    void readsTheOlderTwoFieldCacheFormat() {
        FakeRedis redis = new FakeRedis();
        // 발급 시각 칸이 붙기 전의 형식이다. 배포하는 순간 Redis에 이 모양이 들어 있다
        redis.values.put("kis:token", "tok-old|" + NOW.plusSeconds(86400).getEpochSecond());

        assertThat(store(NOW, redis).token()).isEqualTo("tok-old");
        server.verify(0, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("발급한 토큰을 그대로 준다 — Redis가 죽어도 메모리 사본으로 돈다")
    void issuesAndReturnsTheToken() {
        stub("""
                {"access_token":"tok-1","token_type":"Bearer","expires_in":86400,
                 "access_token_token_expired":"2026-08-19 16:56:34"}
                """);

        assertThat(store(NOW).token()).isEqualTo("tok-1");
    }

    @Test
    @DisplayName("Redis 없이 같은 프로세스에서 동시에 물어도 한 번만 발급한다 — 둘이 함께 발급하면 뒤의 것이 앞의 것을 죽인다")
    void issuesOnceForConcurrentCallersWithoutRedis() throws Exception {
        server.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withFixedDelay(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"access_token\":\"tok-1\",\"access_token_token_expired\":\"2026-08-19 16:56:34\"}")));
        KisTokenStore store = store(NOW);

        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(store::token);
            var second = pool.submit(store::token);
            assertThat(first.get()).isEqualTo("tok-1");
            assertThat(second.get()).isEqualTo("tok-1");
        }
        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("발급 락은 제 것일 때만 푼다 — TTL이 지나 남이 잡은 락을 지우면 동시 발급이 열린다")
    void releasesOnlyItsOwnIssuingLock() throws Exception {
        // ⚠️ 락을 덮어쓰는 시점이 **발급이 도는 중**이어야 뜻이 있다. 시계로 재서 그 창에
        //    들어가면(예전의 sleep(200)) 바쁜 기계에서 창을 지나쳐 버린다 — 스텁 매칭은
        //    지연 **전**에 도므로, 요청이 닿는 순간 걸쇠를 풀어 기다림이 아니라 사실로 창에 선다
        CountDownLatch issuingStarted = new CountDownLatch(1);
        server.stubFor(post(urlPathEqualTo(PATH))
                .andMatching(request -> {
                    issuingStarted.countDown();
                    return MatchResult.exactMatch();
                })
                .willReturn(aResponse().withStatus(200)
                        .withFixedDelay(500)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"access_token\":\"tok-1\",\"access_token_token_expired\":\"2026-08-19 16:56:34\"}")));
        FakeRedis redis = new FakeRedis();
        KisTokenStore store = store(NOW, redis);

        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var issuing = pool.submit(store::token);
            assertThat(issuingStarted.await(5, TimeUnit.SECONDS))
                    .as("발급 요청이 닿지 않았다 — 창 안에 서지 못했으니 이 테스트는 아무것도 못 본다")
                    .isTrue();
            // 발급이 아직 안 끝났어야 덮어쓰기가 뜻을 가진다. 끝난 뒤에 덮어쓰면 제 락을
            // 이미 지운 뒤라 마지막 단언이 저절로 참이 된다 — 조용히 빈 테스트가 되는 자리다
            assertThat(issuing.isDone()).as("창을 지나쳤다 — 덮어쓰기가 아무것도 재지 못한다").isFalse();
            // 우리 락의 TTL이 지나 다른 인스턴스가 잡았다
            redis.values.put("kis:token:issuing", "other-instance");
            assertThat(issuing.get()).isEqualTo("tok-1");
        }
        assertThat(redis.values.get("kis:token:issuing")).isEqualTo("other-instance");
    }

    @Test
    @DisplayName("두 번 물어도 한 번만 발급한다 — 1분 1회 제한과 알림톡 때문에 재사용이 필수다")
    void reusesTheTokenWithinItsLifetime() {
        stub("""
                {"access_token":"tok-1","access_token_token_expired":"2026-08-19 16:56:34"}
                """);
        KisTokenStore store = store(NOW);

        assertThat(store.token()).isEqualTo("tok-1");
        assertThat(store.token()).isEqualTo("tok-1");

        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("만료가 임박하면 다시 받되 1분에 한 번이다 — 그 사이는 받은 토큰을 만료까지 쓴다(매 호출 tokenP를 치던 길)")
    void refreshesBeforeTheExpiryMargin() {
        // 만료가 KST 17:05 = 5분 뒤. 여유(10분) 안이라 유효로 보지 않는다
        stub("""
                {"access_token":"tok-1","access_token_token_expired":"2026-08-18 17:05:00"}
                """);
        MovableClock clock = new MovableClock(NOW);
        KisTokenStore store = new KisTokenStore(RestClient.builder(), credentials("key", "secret"),
                null, clock, KisFixtures.unpaced());

        assertThat(store.token()).isEqualTo("tok-1");
        assertThat(store.token()).as("1분 안에는 다시 발급하지 않는다(1분 1회 제한)").isEqualTo("tok-1");
        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));

        clock.now = NOW.plusSeconds(61);
        store.token();
        server.verify(2, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("만료를 access_token_token_expired로 읽는다 — expires_in은 기준 시각이 없어 못 믿는다")
    void readsTheAbsoluteExpiryNotTheDuration() {
        // expires_in은 24시간이라 말하지만 절대 시각은 6분 뒤다. 절대 시각을 믿어야 재발급한다
        stub("""
                {"access_token":"tok-1","expires_in":86400,
                 "access_token_token_expired":"2026-08-18 17:06:00"}
                """);
        MovableClock clock = new MovableClock(NOW);
        KisTokenStore store = new KisTokenStore(RestClient.builder(), credentials("key", "secret"),
                null, clock, KisFixtures.unpaced());

        store.token();
        clock.now = NOW.plusSeconds(61);
        store.token();

        server.verify(2, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("만료 형식이 깨지면 1시간만 믿는다 — 24시간을 믿으면 그동안 401을 맞고도 안 고친다")
    void fallsBackToAShortLifetimeOnAnUnreadableExpiry() {
        stub("""
                {"access_token":"tok-1","access_token_token_expired":"어제"}
                """);
        KisTokenStore store = store(NOW);

        assertThat(store.token()).isEqualTo("tok-1");
        store.token();

        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("접근토큰이 없는 응답은 실패다 — 빈 토큰으로 시세를 부르면 401만 돌아온다")
    void throwsWhenTheResponseCarriesNoToken() {
        stub("{\"error_description\":\"invalid\"}");

        assertThatThrownBy(() -> store(NOW).token())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("접근토큰");
    }

    @Test
    @DisplayName("키가 없으면 발급조차 안 한다 — 1분에 한 번뿐인 발급을 헛되이 쓰지 않는다")
    void skipsIssuingWithoutKeys() {
        KisTokenStore keyless = new KisTokenStore(RestClient.builder(), credentials("", ""),
                null, Clock.fixed(NOW, ZoneOffset.UTC), KisFixtures.unpaced());

        assertThatThrownBy(keyless::token).hasMessageContaining("앱키");
        server.verify(0, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("발급이 실패하면 1분 동안 다시 발급하지 않는다 — 장애 중 브리핑 한 번이 발급을 연타해 1분 1회 제한을 어겼다")
    void backsOffForAMinuteAfterAFailedIssue() {
        // KIS 5xx(또는 1분 1회 거절)는 기억되지 않아 KIS 호출마다 tokenP를 다시 POST했다 —
        // 브리핑 한 번이 KIS를 여러 번 부르고, 그것이 곧 「1분에 한 번만 발급」을 우리 손으로 어기는 길이다
        server.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(500)));
        MovableClock clock = new MovableClock(NOW);
        KisTokenStore store = new KisTokenStore(RestClient.builder(), credentials("key", "secret"),
                null, clock, KisFixtures.unpaced());

        assertThatThrownBy(store::token).hasMessageContaining("1분에 한 번");
        assertThatThrownBy(store::token).isInstanceOf(IllegalStateException.class);
        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));

        // 1분이 지나면 다시 받아 본다 — 쉬는 동안 굳지 않는다
        clock.now = NOW.plusSeconds(61);
        stub("""
                {"access_token":"tok-1","access_token_token_expired":"2026-08-19 16:56:34"}
                """);
        assertThat(store.token()).isEqualTo("tok-1");
        server.verify(2, postRequestedFor(urlPathEqualTo(PATH)));
    }

    @Test
    @DisplayName("200인데 토큰이 없어도 1분을 쉰다 — HTTP 실패만 쉬면 빈 응답에는 호출마다 다시 POST한다")
    void backsOffAfterAnEmptyIssueResponseToo() {
        stub("{}");
        MovableClock clock = new MovableClock(NOW);
        KisTokenStore store = new KisTokenStore(RestClient.builder(), credentials("key", "secret"),
                null, clock, KisFixtures.unpaced());

        assertThatThrownBy(store::token).hasMessageContaining("접근토큰이 없습니다");
        assertThatThrownBy(store::token).hasMessageContaining("1분에 한 번");
        server.verify(1, postRequestedFor(urlPathEqualTo(PATH)));
    }

    /** 시간을 밀어 볼 수 있는 시계 — 쉬는 시간은 시각으로 풀리므로 그 경계를 넘겨 봐야 한다. */
    private static final class MovableClock extends Clock {

        private Instant now;

        private MovableClock(Instant now) {
            this.now = now;
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }

    @Test
    @DisplayName("예외 메시지에 응답 본문이 새지 않는다 — 이 응답에는 접근토큰이 들어 있다")
    void neverLeaksTheResponseBody() {
        server.stubFor(post(urlPathEqualTo(PATH)).willReturn(aResponse().withStatus(500)
                .withBody("{\"access_token\":\"leaked-token\"}")));

        assertThatThrownBy(() -> store(NOW).token())
                .hasMessageNotContaining("leaked-token")
                .as("연타하면 여기로 떨어지므로 그 사실이 메시지에 드러나야 한다")
                .hasMessageContaining("1분에 한 번");
    }

    private EconomyHelperProperties credentials(
            String appKey, String appSecret) {
        return TestProperties.builder()
                .kisBaseUrl(server.baseUrl())
                .kisCredentials(appKey, appSecret)
                .build();
    }
}
