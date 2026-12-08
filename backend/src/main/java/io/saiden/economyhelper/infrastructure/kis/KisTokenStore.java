package io.saiden.economyhelper.infrastructure.kis;

import static io.saiden.economyhelper.shared.domain.Calendars.SEOUL;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.saiden.economyhelper.config.EconomyHelperProperties.Kis;
import io.saiden.economyhelper.config.EconomyHelperProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * 한국투자증권 접근토큰 — <b>캐시가 최적화가 아니라 필수다.</b>
 *
 * <p>실제로 발급해 확인한 성질이 넷이다.
 *
 * <ul>
 *   <li><b>유효기간이 24시간</b>이다({@code expires_in=86400}, 실측)
 *   <li><b>1분에 한 번만 발급된다.</b> 요청마다 발급하면 차단된다
 *   <li><b>발급마다 계정주에게 알림톡이 간다.</b> 차단이 아니라 이것이 더 큰 문제다 —
 *       요청마다 발급하면 사용자 휴대폰이 하루 종일 울린다
 *   <li>6시간 안에 다시 요청하면 <b>같은 토큰</b>을 준다. 즉 재발급은 이득이 없다
 * </ul>
 *
 * <p><b>만료는 {@code access_token_token_expired}로 읽는다.</b> {@code expires_in}은 기준 시각이
 * 없어 "언제부터 86400초인지"를 알 수 없다 — 서버는 만료로 보는데 우리는 유효로 보는 어긋남이
 * 보고돼 있다(수천 초 규모). 저쪽이 준 절대 시각을 쓰는 편이 정확하다. 그 문자열은
 * {@code yyyy-MM-dd HH:mm:ss} 꼴이고 <b>표준시대가 없다</b> — KST로 읽는다.
 *
 * <p><b>Redis에 두는 이유는 인스턴스가 늘어도 토큰이 하나여야 하기 때문이다</b>
 * ({@code FmpQuotaGuard}가 쿼터 카운터를 Redis에 두는 것과 같다).
 *
 * <p><b>KIS가 토큰을 거절하면 버린다</b>({@link #invalidate(String)}). 무효 토큰에 401이 아니라
 * HTTP 500이 오므로 호출자가 그걸 알아보고 불러 준다({@code KisHeaders.isInvalidToken}).
 *
 * <p><b>Redis가 죽으면 프로세스 사본을 쓴다 — {@code FmpQuotaGuard}와 반대 방향이다.</b>
 * 쿼터 카운터는 못 읽으면 그냥 호출을 통과시킨다(한도 초과의 대가가 작다). 여기는 반대로
 * 발급이 비싸다(1분 제한 + 알림톡). 그래서 Redis가 안 되면 메모리에 든 것을 쓰고, 둘 다 없을
 * 때만 발급한다. <b>재발급 시각 도장도 같다</b> — 프로세스 사본과 Redis 중 늦은 쪽을 믿는다
 * ({@code BinanceBanGate}와 같은 판단이다). 도장을 잊으면 호출마다 발급한다.
 */
@Component
public class KisTokenStore {

    private static final Logger log = LoggerFactory.getLogger(KisTokenStore.class);

    private static final String KEY = "kis:token";

    /**
     * "이 시각 뒤에 다시 발급해도 된다" 도장. <b>죽은 토큰을 버렸다는 사실을 인스턴스끼리
     * 공유하는 자리</b>이기도 하다 — 이게 없으면 인스턴스마다 따로 재발급을 시도한다.
     */
    private static final String REISSUE_AFTER_KEY = "kis:token:reissue-after";

    /** 발급을 직렬화하는 락. 동시 발급은 서로를 무효화한다 — 그 상태를 우리가 만들지 않는다. */
    private static final String LOCK_KEY = "kis:token:issuing";

    private static final String PATH = "/oauth2/tokenP";
    /**
     * ⚠️ <b>{@code uuuu}와 STRICT</b>(docs/design.md 4.8). SMART면 틀린 날짜가 조용히
     * 고쳐져 <b>죽은 토큰을 살았다고 볼 수 있다</b>. STRICT면 던지고 {@code expiryOf}가 1시간으로
     * 떨어뜨린다 — 틀린 시각보다 짧은 시각이 낫다.
     */
    private static final DateTimeFormatter EXPIRY = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT);

    /**
     * 만료 직전을 유효로 보지 않는다.
     *
     * <p>발급이 1분에 한 번뿐이라, 만료 순간에 걸려 실패하면 그 뒤 1분이 통째로 막힌다.
     * 미리 갈아 두는 편이 싸다.
     */
    private static final Duration MARGIN = Duration.ofMinutes(10);

    /**
     * <b>발급 뒤 이 시간 안의 재요청에는 KIS가 같은 토큰을 돌려준다</b>(실측 — 클래스 javadoc의
     * 네 번째 성질). 그 규칙이 <b>죽은 토큰에도 걸린다</b>는 것이 함정이다: 캐시를 지우고 다시
     * 발급해도 같은 죽은 토큰이 온다. 그래서 무효를 알아차려도 이만큼은 기다려야 하고,
     * 기다리지 않으면 알림톡만 한 번 더 가고 결과는 같다.
     */
    private static final Duration SAME_TOKEN_WINDOW = Duration.ofHours(6);

    /** 발급 락을 쥐고 있는 시간. 발급 한 번은 1초대이므로 넉넉하고, 죽어도 곧 풀린다. */
    private static final Duration LOCK_TTL = Duration.ofSeconds(30);

    /**
     * 발급이 <b>실패한</b> 뒤 쉬는 시간 — 1분에 한 번뿐인 발급이라 그 안의 재시도는 거절만 더 받는다.
     *
     * <p>기억하지 않으면 KIS 호출마다 {@code tokenP}를 다시 POST한다 — 장애 중 브리핑 한 번이
     * KIS 호출마다 발급을 연타했고, 그것이 곧 이 클래스가 지키려는 「1분에 한 번만 발급」을 우리 손으로 어기는 길이다.
     * {@code StockListings.REFRESH_BACKOFF}와 같은 모양이다. 짧게 잡는 이유는 상대가 살아나면 곧 받으려는 것이다.
     */
    private static final Duration ISSUE_BACKOFF = Duration.ofMinutes(1);

    /** 값이 내 것일 때만 지운다 — {@link #releaseIssuingLock()}. */
    private static final RedisScript<Long> RELEASE_IF_OWNER = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final RestClient restClient;
    private final String appKey;
    private final String appSecret;
    private final StringRedisTemplate redis;
    private final Clock clock;
    private final KisThrottle throttle;

    /** Redis가 죽었을 때 쓸 사본. 발급이 비싸서 들고 있는다. */
    private volatile Cached memory;

    /** 재발급 시각 도장의 프로세스 사본 — Redis가 죽거나 비워져도 이 인스턴스만은 기다린다. */
    private volatile Instant localReissueAfter = Instant.EPOCH;

    /**
     * 발급 실패 뒤 쉬는 시간의 끝({@link #ISSUE_BACKOFF}). <b>프로세스 사본뿐이다</b> — Redis에 쓰지 않는다.
     * 죽은 토큰의 6시간 창과 달리 인스턴스끼리 나눌 사실이 아니다(실패는 저마다 겪고, 성공한 쪽의 토큰은 Redis로 공유된다).
     * 발급이 성공하면 지운다.
     */
    private volatile Instant issueFailedUntil = Instant.EPOCH;

    /**
     * 이 프로세스 안의 발급 줄. <b>Redis 락만으로는 모자란다</b> — Redis가 죽으면 락이 늘 「잡혔다」를 줘서
     * 같은 프로세스의 두 요청이 함께 발급하고, 뒤의 것이 앞의 것을 무효로 만든다. 뒤에 온 요청은 기다렸다가
     * 앞이 받은 토큰을 쓴다. {@code synchronized}가 아닌 이유는 가상 스레드다.
     */
    private final ReentrantLock issuing = new ReentrantLock();

    /** 이 프로세스의 락 소유 표시 — 풀 때 남의 락을 지우지 않으려고 값을 대 본다. */
    private final String lockOwner = UUID.randomUUID().toString();

    public KisTokenStore(RestClient.Builder builder,
                         EconomyHelperProperties properties,
                         StringRedisTemplate redis,
                         Clock clock,
                         KisThrottle throttle) {
        Kis kis = properties.market().kis();
        this.restClient = builder.baseUrl(kis.baseUrl()).build();
        // 끝의 개행·공백은 설정이 이미 뗐다(EconomyHelperProperties.secret)
        this.appKey = kis.appKey();
        this.appSecret = kis.appSecret();
        this.redis = redis;
        this.clock = clock;
        this.throttle = throttle;
    }

    /**
     * @return 아직 유효한 접근토큰
     * @throws IllegalStateException 키가 없거나 발급이 실패했을 때. <b>던져야</b> 상위
     *                               서비스({@code FxService}·{@code StockService})가 다음 출처로
     *                               넘어간다
     */
    public String token() {
        Instant now = clock.instant();

        Cached cached = memory;
        if (cached != null && cached.usableAt(now)) {
            return cached.token();
        }
        Cached shared = readShared(now);
        if (shared != null) {
            memory = shared;
            return shared.token();
        }
        // 죽은 토큰을 버린 직후다. 이 창 안에서는 발급해도 같은 죽은 토큰이 오므로
        // 부르지 않고 던진다 — 던져야 상위 서비스가 다음 출처로 넘어간다
        Instant reissueAfter = reissueAfter();
        if (reissueAfter != null && now.isBefore(reissueAfter)) {
            throw new IllegalStateException(
                    "KIS 토큰이 무효로 확인돼 버렸습니다 — " + Duration.between(now, reissueAfter).toMinutes()
                            + "분 뒤에 다시 발급합니다 (6시간 안에는 같은 죽은 토큰이 돌아옵니다)");
        }
        return issue();
    }

    /**
     * <b>KIS가 이 토큰을 거절했다</b>({@code msg_cd=EGW00121}) — 들고 있는 것이 그 토큰이면 버린다.
     *
     * <p>안 버리면 토큰이 기록된 만료까지(최대 24시간) 남아 모든 KIS 호출이 실패한다
     * ({@link KisHeaders#reasonOf} 참고).
     *
     * <p><b>즉시 재발급하지 않는다.</b> {@link #SAME_TOKEN_WINDOW} 안에는 같은 죽은 토큰이
     * 오기 때문이다. 대신 "언제 뒤에 발급해도 되는지"를 Redis와 프로세스 사본에 남기고, 그 시각이
     * 지나면 {@link #token()}의 평상시 경로가 새로 받아 스스로 낫는다.
     *
     * <p>⚠️ <b>실패한 토큰을 받아 대 본다.</b> 같은 죽은 토큰을 든 요청 둘이 차례로 부르면 두 번째는
     * 이미 비워진 자리를 본다 — 그때 발급 시각을 모른다고 「지금부터 6시간」을 찍으면 앞이 찍은
     * 도장을 늦춰 KIS를 헛되이 막는다. 그래서 <b>들고 있는 것이 다른 토큰이면 아무것도 안 하고</b>,
     * 도장은 <b>늦추지 않는다</b>(이미 있으면 둘 중 이른 쪽).
     *
     * <p>⚠️ <b>{@code EGW00304}(잘못된 앱시크릿)에는 부르지 않는다.</b> 그것도 500으로 오지만
     * 재발급으로 낫지 않는다 — 사람이 키를 고쳐야 한다. 버리면 멀쩡한 토큰을 잃고 알림톡만
     * 한 번 더 간다. 판정은 {@link KisHeaders#isInvalidToken}이 한다.
     *
     * @param failedToken KIS가 거절한 그 토큰 — 호출에 실었던 값
     */
    public void invalidate(String failedToken) {
        Instant now = clock.instant();
        // Redis는 한 번만 읽는다 — 메모리 사본이 없을 때 같은 값을 두 번 읽던 것
        Cached shared = readAny();
        Cached current = memory != null ? memory : shared;
        if (current != null && !current.token().equals(failedToken)) {
            // 그사이 다른 요청·인스턴스가 갈아 끼웠다. 앞 토큰의 실패로 새 토큰을 지우지 않는다
            return;
        }
        // 메모리 사본만 보고 Redis를 지우면 안 된다 — 다른 인스턴스가 이미 버리고 새로 받아 둔 토큰일 수 있다.
        // 그때는 죽은 사본만 버리고 공유된 새 토큰을 쓴다(도장도 찍지 않는다 — 막을 이유가 없다)
        if (shared != null && !shared.token().equals(failedToken)) {
            memory = null;
            return;
        }
        // 발급 시각을 알면 정확히 그때부터 6시간이다. 모르면(옛 형식·이미 비워짐) 지금부터 세어
        // 규칙을 어기지 않는 쪽으로 기운다 — 늦게 낫는 것이 알림톡을 헛되이 쓰는 것보다 낫다.
        // 다만 앞서 찍힌 도장이 있으면 그보다 늦추지 않는다
        Instant issuedAt = current == null || current.issuedAt() == null ? now : current.issuedAt();
        Instant reissueAfter = issuedAt.plus(SAME_TOKEN_WINDOW);
        Instant stamped = reissueAfter();
        if (stamped != null && stamped.isAfter(now) && stamped.isBefore(reissueAfter)) {
            reissueAfter = stamped;
        }

        memory = null;
        try {
            redis.delete(KEY);
        } catch (RuntimeException e) {
            // 공유에 실패해도 이 인스턴스는 사본을 버렸다. 다른 인스턴스가 제 차례에 겪는다
            log.warn("[kis] 무효 토큰 삭제(Redis) 실패 — 이 인스턴스만 버립니다: {}", e.toString());
        }
        markReissueAfter(reissueAfter, now);
        log.error("[kis] 토큰이 무효입니다(EGW00121) — 버렸습니다. {}부터 다시 발급합니다. "
                + "재발급을 앞당겨도 낫지 않습니다: 발급 6시간 안의 재요청에는 KIS가 같은 죽은 "
                + "토큰을 돌려줍니다", reissueAfter);
    }

    /**
     * 재발급 허용 시각 — 프로세스 사본과 Redis 중 <b>늦은 쪽</b>. 둘 다 없으면 {@code null}이고 그때는
     * 막지 않는다.
     */
    private Instant reissueAfter() {
        Instant local = localReissueAfter;
        Instant shared = sharedReissueAfter();
        Instant later = shared != null && shared.isAfter(local) ? shared : local;
        return Instant.EPOCH.equals(later) ? null : later;
    }

    /** Redis의 도장. 없거나 못 읽으면 {@code null} — 도장이 깨졌다고 KIS를 영영 못 부르게 하지 않는다. */
    private Instant sharedReissueAfter() {
        try {
            String stored = redis.opsForValue().get(REISSUE_AFTER_KEY);
            return stored == null ? null : Instant.ofEpochSecond(Long.parseLong(stored.trim()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 만료를 따지지 않고 든 것을 그대로 — 버릴 때는 죽은 것의 발급 시각이 필요하다. */
    private Cached readAny() {
        try {
            return Cached.parse(redis.opsForValue().get(KEY));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Redis에 든 것. 못 읽으면 {@code null} — 장애를 여기서 삼키고 메모리·발급으로 넘어간다. */
    private Cached readShared(Instant now) {
        try {
            String stored = redis.opsForValue().get(KEY);
            Cached parsed = Cached.parse(stored);
            return parsed != null && parsed.usableAt(now) ? parsed : null;
        } catch (RuntimeException e) {
            log.warn("[kis] 토큰 캐시(Redis) 조회 실패 — 메모리 사본으로 넘어갑니다: {}", e.toString());
            return null;
        }
    }

    private String issue() {
        if (appKey.isBlank() || appSecret.isBlank()) {
            throw new IllegalStateException("KIS 앱키가 없습니다");
        }
        try {
            if (!issuing.tryLock(LOCK_TTL.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("KIS 토큰 발급을 기다리다 시간이 다 됐습니다");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("KIS 토큰 발급을 기다리다 중단됐습니다");
        }
        try {
            // 줄을 서는 동안 앞 요청이 받았을 수 있다 — 그걸 쓰면 발급 한 번·알림톡 한 통이 준다
            Cached cached = memory;
            if (cached != null && cached.usableAt(clock.instant())) {
                return cached.token();
            }
            // 방금 실패했으면 간격 문도 POST도 타지 않고 던진다 — 던져야 상위 서비스가 다음 출처로 넘어간다.
            // 락 안에서 보는 이유는 쿨다운과 같다: 줄 선 요청들이 앞의 실패를 못 본 채 차례로 발급하면 안 된다
            Instant failedUntil = issueFailedUntil;
            Instant at = clock.instant();
            if (at.isBefore(failedUntil)) {
                if (cached != null && cached.expiresAt().isAfter(at)) {
                    // 만료가 가까운 토큰을 막 받은 경우다 — 쉬는 동안은 그것을 끝까지 쓴다
                    return cached.token();
                }
                throw new IllegalStateException("KIS 토큰 발급이 방금 실패해 " + Duration.between(at, failedUntil).toSeconds()
                        + "초 뒤에 다시 시도합니다 (1분에 한 번만 발급됩니다)");
            }
            return issueAcrossInstances();
        } finally {
            issuing.unlock();
        }
    }

    private String issueAcrossInstances() {
        // ⚠️ 인스턴스가 둘이면 동시 발급이 서로를 무효화한다 — 앱키당 활성 토큰이 하나이고
        //    1분 안의 두 번째 발급이 뒤의 것을 죽인다. 그 상태를 우리 손으로 만들지 않는다.
        //    락을 못 잡으면 기다리지 않고 던진다: 상대가 곧 Redis에 넣을 것이고, 그때까지
        //    이 요청은 다음 출처로 넘어가는 편이 사용자를 덜 기다리게 한다
        if (!acquireIssuingLock()) {
            throw new IllegalStateException(
                    "KIS 토큰을 다른 인스턴스가 발급하는 중입니다 — 동시 발급은 서로를 무효화합니다");
        }
        try {
            // 락을 잡는 사이 상대가 넣었을 수 있다. 여기서 한 번 더 보는 것이 알림톡 한 통이다
            Cached shared = readShared(clock.instant());
            if (shared != null) {
                memory = shared;
                return shared.token();
            }
            // ⚠️ 쿨다운도 여기서 다시 본다. token()의 검사는 락 **밖**이라, 둘이 함께 통과한 뒤
            //    첫 번째가 발급에 실패하며 도장을 찍어도(만료 역전·무효 확인) 두 번째는 그것을
            //    못 본 채 락을 잡는다. 그러면 몇 초 사이에 발급이 두 번 나가 **1분 1회 제한을
            //    지키려고 만든 이 설계가 스스로 그것을 어긴다** — 알림톡도 그만큼 간다.
            //    락 밖의 검사는 줄을 안 세우기 위한 것이고, 진짜 판정은 이 안쪽이다
            Instant blockedUntil = reissueAfter();
            if (blockedUntil != null && clock.instant().isBefore(blockedUntil)) {
                throw new IllegalStateException(
                        "KIS 토큰 재발급이 " + blockedUntil + "까지 막혀 있습니다 — "
                                + "6시간 안에는 같은 죽은 토큰이 돌아옵니다");
            }
            Issued issued = request();
            if (issued == null || issued.accessToken() == null || issued.accessToken().isBlank()) {
                // 200이어도 토큰이 없으면 발급 실패다 — 여기서도 쉬어야 다음 호출이 또 POST하지 않는다
                issueFailedUntil = clock.instant().plus(ISSUE_BACKOFF);
                throw new IllegalStateException("KIS 토큰 응답에 접근토큰이 없습니다 (1분에 한 번만 발급됩니다)");
            }
            // 발급 시각은 응답을 받은 지금이다 — 락·간격 문을 기다리기 전의 시각을 쓰면 6시간 창이 그만큼 일찍 열린다
            Instant now = clock.instant();
            Cached fresh = new Cached(issued.accessToken(), expiryOf(issued, now), now);
            // ⚠️ 만료가 **이미 지난** 토큰이 온다 — 죽은 토큰을 돌려줄 때의 모양이다(→ ADR-0001).
            //    담으면 usableAt()이 즉시 거짓이 되어 **호출마다 발급을 시도**하고, 그건 1분 1회
            //    제한을 우리가 어기는 길이다. 창을 세우고 던진다.
            //    ⚠️ MARGIN(10분)이 아니라 '지났는가'로 잰다 — 5분 남은 토큰은 5분 동안 진짜로 쓸 수
            //    있고, 그걸 죽었다고 하면 수명 끝에 걸린 정상 발급까지 막는다
            if (!fresh.expiresAt().isAfter(now)) {
                markReissueAfter(now.plus(SAME_TOKEN_WINDOW), now);
                throw new IllegalStateException(
                        "KIS가 이미 만료된 토큰을 줬습니다 (만료 " + fresh.expiresAt()
                                + ") — 앞서 발급한 토큰이 죽었다는 뜻입니다. 6시간 뒤에 다시 받습니다");
            }
            memory = fresh;
            // ⚠️ 살아는 있지만 MARGIN(10분) 안에 끝나는 토큰이면 usableAt()이 거짓이라, 쉬는 창이 없으면 다음 호출마다
            //    다시 발급한다(1분 1회 제한과 알림톡). 1분을 쉬고, 그동안은 이 토큰을 만료까지 쓴다({@link #issue})
            if (fresh.usableAt(now)) {
                issueFailedUntil = Instant.EPOCH;
            } else {
                issueFailedUntil = now.plus(ISSUE_BACKOFF);
                log.warn("[kis] 발급받은 토큰이 {}에 끝납니다 — 1분 뒤에 다시 받습니다", fresh.expiresAt());
            }
            writeShared(fresh, now);
            log.info("[kis] 접근토큰을 발급했습니다 — 만료 {}", fresh.expiresAt());
            return fresh.token();
        } finally {
            releaseIssuingLock();
        }
    }

    /**
     * @return 락을 잡았는가. <b>Redis가 죽으면 참을 준다</b> — 그때는 인스턴스가 서로를 못 보므로
     *         막을 방법이 없고, 발급을 아예 못 하게 하면 Redis 장애가 KIS 장애로 번진다
     *         ({@code FmpQuotaGuard}가 카운터를 못 읽을 때 통과시키는 것과 같은 방향이다)
     */
    private boolean acquireIssuingLock() {
        try {
            return !Boolean.FALSE.equals(
                    redis.opsForValue().setIfAbsent(LOCK_KEY, lockOwner, LOCK_TTL));
        } catch (RuntimeException e) {
            log.warn("[kis] 발급 락(Redis) 실패 — 락 없이 발급합니다: {}", e.toString());
            return true;
        }
    }

    /**
     * <b>제 것일 때만 지운다.</b> 발급이 {@link #LOCK_TTL}을 넘기면 락이 풀려 다른 인스턴스가 잡을 수 있는데,
     * 그때 그냥 지우면 남의 락을 지워 세 번째가 함께 발급한다. 비교와 삭제가 한 번에 일어나야 해서 스크립트다.
     */
    private void releaseIssuingLock() {
        try {
            redis.execute(RELEASE_IF_OWNER, List.of(LOCK_KEY), lockOwner);
        } catch (RuntimeException e) {
            // TTL이 곧 풀어 준다
            log.debug("[kis] 발급 락 해제 실패: {}", e.toString());
        }
    }

    /**
     * 재발급 허용 시각을 남긴다 — 프로세스 사본에도. {@link #invalidate(String)}와 만료 역전이 함께 쓴다.
     * 사본은 그대로 덮는다 — 늦추지 않는 판단은 부르는 쪽이 이미 했다.
     */
    private void markReissueAfter(Instant reissueAfter, Instant now) {
        Duration ttl = Duration.between(now, reissueAfter);
        if (!ttl.isPositive()) {
            return;
        }
        localReissueAfter = reissueAfter;
        try {
            redis.opsForValue().set(REISSUE_AFTER_KEY,
                    Long.toString(reissueAfter.getEpochSecond()), ttl);
        } catch (RuntimeException e) {
            log.warn("[kis] 재발급 시각 표시(Redis) 실패: {}", e.toString());
        }
    }

    /**
     * {@code access_token_token_expired}를 KST로 읽는다. 못 읽으면 보수적으로 1시간만 믿는다 —
     * 형식이 바뀌었는데 24시간을 믿으면 그동안 401을 맞으면서도 재발급하지 않는다.
     */
    private Instant expiryOf(Issued issued, Instant now) {
        String raw = issued.expiredAt();
        if (raw == null || raw.isBlank()) {
            return now.plus(Duration.ofHours(1));
        }
        try {
            return LocalDateTime.parse(raw.trim(), EXPIRY).atZone(SEOUL).toInstant();
        } catch (RuntimeException e) {
            log.warn("[kis] 토큰 만료 시각을 해석하지 못했습니다 — 1시간만 씁니다: {}", raw);
            return now.plus(Duration.ofHours(1));
        }
    }

    private void writeShared(Cached fresh, Instant now) {
        Duration ttl = Duration.between(now, fresh.expiresAt());
        if (!ttl.isPositive()) {
            return;
        }
        try {
            redis.opsForValue().set(KEY, fresh.serialized(), ttl);
        } catch (RuntimeException e) {
            // 공유에 실패해도 이 인스턴스는 메모리 사본으로 돈다
            log.warn("[kis] 토큰 캐시(Redis) 저장 실패 — 이 인스턴스만 씁니다: {}", e.toString());
        }
    }

    /**
     * 예외를 <b>다시 감싸서</b> 던진다.
     *
     * <p>이 응답 본문에는 접근토큰이 들어 있다. RestClient 예외 메시지가 본문을 담을 수 있어
     * 그대로 흘리면 토큰이 로그에 남는다 — {@code FmpApi}·{@code KeximFxClient}가 URL에 실린
     * 키를 가리는 것과 같은 규칙이다.
     */
    private Issued request() {
        // ⚠️ **발급도 같은 앱키의 호출이다.** HttpTimeouts가 풀을 공유하므로 토큰 POST와 시세
        //    GET이 간격 없이 같은 커넥션으로 나가면 KisThrottle의 실측 표 그대로 거절된다
        //    (재사용 커넥션 · 0.2초 간격 → HTTP 500 초당 거래건수 초과). 대가는 24시간에 한 번 1초다.
        throttle.pace();
        try {
            return restClient.post()
                    .uri(PATH)
                    .body(Map.of("grant_type", "client_credentials",
                            "appkey", appKey, "appsecret", appSecret))
                    .retrieve()
                    .body(Issued.class);
        } catch (RuntimeException e) {
            // 1분에 한 번뿐이라 연타하면 여기로 떨어진다. 그 사실을 메시지로 구분해 두고, 1분은 다시 부르지 않는다
            issueFailedUntil = clock.instant().plus(ISSUE_BACKOFF);
            log.warn("[kis] 토큰 발급 실패 — {} 동안 다시 발급하지 않습니다: {}", ISSUE_BACKOFF, e.getClass().getSimpleName());
            throw new IllegalStateException(
                    "KIS 토큰 발급 실패 (1분에 한 번만 발급됩니다): " + e.getClass().getSimpleName());
        }
    }

    /**
     * 토큰과 만료, 그리고 <b>발급 시각</b>. Redis에는 {@code 토큰|만료초|발급초} 한 줄로 담는다.
     *
     * <p><b>발급 시각을 담는 이유는 {@link #invalidate(String)} 하나다.</b> 무효를 알아차렸을 때
     * "언제부터 6시간인가"를 알아야 하는데, 그 기준이 발급 시각이다. 없으면 알아차린 시각부터
     * 세어 최대 6시간을 더 기다리게 된다.
     *
     * <p>⚠️ <b>두 칸짜리 옛 형식을 그대로 읽는다.</b> 배포 순간 Redis에 이미 들어 있는 값이
     * 그 모양이고, 못 읽으면 {@code null}이 되어 <b>멀쩡한 토큰을 버리고 재발급</b>한다 —
     * 1분 1회 제한과 알림톡이 걸린 자리에서 그건 비싼 실수다.
     */
    private record Cached(String token, Instant expiresAt, Instant issuedAt) {

        boolean usableAt(Instant now) {
            return now.plus(MARGIN).isBefore(expiresAt);
        }

        String serialized() {
            return token + '|' + expiresAt.getEpochSecond()
                    + '|' + (issuedAt == null ? "" : Long.toString(issuedAt.getEpochSecond()));
        }

        static Cached parse(String stored) {
            if (stored == null) {
                return null;
            }
            // 「토큰|만료|발급」(발급은 비어 있을 수 있다) 또는 옛 「토큰|만료」. 토큰 자체에 |가 없다는 보장이 없어
            // 오른쪽에서 센다 — 뒤 칸들만 숫자다
            boolean noIssuedAt = stored.endsWith("|");
            String body = noIssuedAt ? stored.substring(0, stored.length() - 1) : stored;
            int last = body.lastIndexOf('|');
            if (last < 0) {
                return null;
            }
            String head = body.substring(0, last);
            String tail = body.substring(last + 1);
            int previous = noIssuedAt ? -1 : head.lastIndexOf('|');
            try {
                String token = previous < 0 ? head : head.substring(0, previous);
                String expiry = previous < 0 ? tail : head.substring(previous + 1);
                Instant issuedAt = previous < 0 ? null : Instant.ofEpochSecond(Long.parseLong(tail));
                Instant expiresAt = Instant.ofEpochSecond(Long.parseLong(expiry));
                return token.isBlank() ? null : new Cached(token, expiresAt, issuedAt);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    /**
     * @param expiredAt {@code access_token_token_expired} — 표준시대 없는 KST 문자열.
     *                  {@code expires_in}은 기준 시각이 없어 쓰지 않는다
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Issued(@JsonProperty("access_token") String accessToken,
                  @JsonProperty("access_token_token_expired") String expiredAt) {}
}
