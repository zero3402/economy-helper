package io.saiden.economyhelper.telegram.adapter.out;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.http.Fault;
import io.saiden.economyhelper.config.EconomyHelperProperties;
import io.saiden.economyhelper.shared.support.FailureReason;
import io.saiden.economyhelper.testsupport.TestProperties;
import io.saiden.economyhelper.testsupport.WireMockTest;
import java.net.ConnectException;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@WireMockTest.WireMockOptions(http2PlainDisabled = true)
class TelegramClientTest extends WireMockTest {


    /**
     * ⚠️ <b>순서가 값이다.</b> {@code resetAll()}이 기본 스텁보다 <b>먼저</b> 와야 한다 —
     * 거꾸로 두면 방금 깐 스텁을 지워 이 클래스가 통째로 무너진다.
     *
     * <p>기본 스텁을 테스트마다 다시 깔아야 하는 이유가 그것이다. 이 클래스는 요청 기록에
     * 가장 많이 기대는데({@code getAllServeEvents().get(0)} · {@code findAll(...).get(0)}),
     * 그 인덱스 0은 「이 테스트가 낸 첫 요청」을 뜻하므로 비우지 않으면 앞 테스트 것을 읽는다.
     */
    @BeforeEach
    void resetAndStubOk() {
        server.stubFor(post(anyUrl()).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":true}")));
    }

    @Test
    @DisplayName("봇 토큰을 경로에 넣고 chat_id·text를 스네이크케이스로 보낸다")
    void postsSendMessageWithSnakeCaseFields() {
        client().send("12345", null, null, "안녕하세요", false);

        server.verify(postRequestedFor(urlPathEqualTo("/bottest-token/sendMessage"))
                .withRequestBody(equalToJson("""
                        {"chat_id":"12345","text":"안녕하세요","parse_mode":"HTML","disable_web_page_preview":true}""")));
    }

    @Test
    @DisplayName("붙여 넣은 값 끝의 개행을 뗀다 — 안 떼면 토큰이 경로에 %0A로 실려 모든 발송이 404다")
    void trimsPastedWhitespaceFromTokenAndChatId() {
        // .env·대시보드에서 복사한 값은 끝에 개행·공백이 붙기 쉽다. 토큰은 URI 경로에 그대로
        // 들어가므로 한 글자가 봇 전체를 죽인다 — KIS가 같은 자리에서 403 EGW00105를 맞았고
        // (EconomyHelperProperties가 키를 다듬는다), 웹훅 secret도 같은 이유로 다듬는다
        new TelegramClient(RestClient.builder(), TestProperties.builder()
                .telegramBaseUrl(server.baseUrl()).botToken("test-token\n")
                .chatId(" default-chat ").telegramMinInterval(Duration.ZERO)
                .build())
                .send("안녕하세요", false);

        server.verify(postRequestedFor(urlPathEqualTo("/bottest-token/sendMessage"))
                .withRequestBody(equalToJson("""
                        {"chat_id":"default-chat","text":"안녕하세요",\
                        "parse_mode":"HTML","disable_web_page_preview":true}""")));
    }

    @Test
    @DisplayName("토픽을 주면 message_thread_id로 실어 보낸다 — 포럼에서 그 토픽에 뜬다")
    void carriesForumTopicId() {
        client().send("12345", 7, null, "안녕하세요", false);

        server.verify(postRequestedFor(anyUrl())
                .withRequestBody(equalToJson("""
                        {"chat_id":"12345","message_thread_id":7,"text":"안녕하세요",\
                        "parse_mode":"HTML","disable_web_page_preview":true}""")));
    }

    @Test
    @DisplayName("토픽이 없으면 필드 자체를 뺀다 — null을 실으면 포럼이 아닌 방에서 거절당한다")
    void omitsThreadIdEntirelyWhenAbsent() {
        client().send("12345", null, null, "안녕하세요", false);

        server.verify(postRequestedFor(anyUrl())
                .withRequestBody(equalToJson("""
                        {"chat_id":"12345","text":"안녕하세요","parse_mode":"HTML","disable_web_page_preview":true}""")));
        assertThat(server.getAllServeEvents().get(0).getRequest().getBodyAsString())
                .as("키가 null로라도 남아 있으면 안 된다").doesNotContain("message_thread_id");
    }

    @Test
    @DisplayName("chat_id를 생략하면 설정된 기본 채팅방의 Notice 토픽으로 간다 — 정기 발송 경로")
    void usesDefaultChatIdAndNoticeTopicForDigest() {
        client().send("정기 발송", false);

        server.verify(postRequestedFor(anyUrl())
                .withRequestBody(equalToJson("""
                        {"chat_id":"default-chat","message_thread_id":3,"text":"정기 발송",\
                        "parse_mode":"HTML","disable_web_page_preview":true}""")));
    }

    @Test
    @DisplayName("답글로 달면 원 명령 번호를 실어 보낸다 — 여럿이 동시에 검색해도 답이 섞이지 않는다")
    void repliesToTheCommandThatAskedForIt() {
        client().send("12345", 7, 4821, "증시 '삼성전자'", false);

        server.verify(postRequestedFor(anyUrl())
                .withRequestBody(equalToJson("""
                        {"chat_id":"12345","message_thread_id":7,"text":"증시 '삼성전자'",\
                        "parse_mode":"HTML","disable_web_page_preview":true,\
                        "reply_to_message_id":4821,"allow_sending_without_reply":true}""")));
    }

    @Test
    @DisplayName("정기 발송에는 답글을 달지 않는다 — 브리핑은 인용할 명령이 없다")
    void digestCarriesNoReplyFields() {
        client().send("정기 발송", false);

        assertThat(server.getAllServeEvents().get(0).getRequest().getBodyAsString())
                .as("키가 null로라도 남아 있으면 안 된다")
                .doesNotContain("reply_to_message_id")
                .doesNotContain("allow_sending_without_reply");
    }

    @Test
    @DisplayName("토픽 ID가 숫자가 아니면 기동에서 실패한다 — 발송 때 터지면 그날 브리핑을 통째로 잃는다")
    void rejectsNonNumericTopicIdAtStartup() {
        assertThatThrownBy(() -> new TelegramClient(
                RestClient.builder(), properties("토픽3", Duration.ZERO)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("토픽3");

        assertThat(TelegramClient.topicId("")).as("비면 지정하지 않는다").isNull();
        assertThat(TelegramClient.topicId("12")).as("붙여 넣은 공백은 설정이 이미 뗐다(EconomyHelperProperties.secret)").isEqualTo(12);
    }

    @Test
    @DisplayName("4096자를 넘으면 잘라 보낸다 — 전부 실패하는 것보다 일부라도 가는 게 낫다")
    void truncatesOverlongMessages() {
        String tooLong = "가".repeat(5000);

        String truncated = HtmlTruncator.truncate(tooLong, 4096);

        assertThat(truncated).hasSize(4096).endsWith("…");
        assertThat(HtmlTruncator.truncate("짧은 메시지", 4096)).isEqualTo("짧은 메시지");
    }

    @Test
    @DisplayName("200 + ok:false는 실패다 — 성공으로 세면 브리핑이 안 왔는데 '발송 완료'가 남는다")
    void treatsOkFalseAsFailure() {
        server.stubFor(post(anyUrl()).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":false,\"error_code\":400,"
                        + "\"description\":\"Bad Request: chat not found\"}")));

        assertThatThrownBy(() -> client().send("12345", null, null, "안녕하세요", false))
                .as("무엇을 고쳐야 하는지가 description에 적혀 있다 — 그 문장을 그대로 실어 올린다")
                .hasMessageContaining("chat not found")
                .hasMessageContaining("400");
    }

    @Test
    @DisplayName("429는 retry_after만큼 기다렸다 한 번 더 보낸다 — 브리핑 뒤쪽 통이 그룹 한도에 걸려 사라지던 것")
    void waitsRetryAfterThenResendsOnce() {
        server.stubFor(post(anyUrl()).inScenario("429").whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(429)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests: retry after 1\","
                                + "\"parameters\":{\"retry_after\":1}}"))
                .willSetStateTo("waited"));
        server.stubFor(post(anyUrl()).inScenario("429").whenScenarioStateIs("waited")
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"ok\":true}")));

        long started = System.nanoTime();
        client().send("12345", null, null, "안녕하세요", false);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(950));
        server.verify(2, postRequestedFor(urlPathEqualTo("/bottest-token/sendMessage")));
    }

    @Test
    @DisplayName("다시 보낸 것도 429면 더 기다리지 않고 올린다 — 재시도는 한 번뿐이다")
    void givesUpOnSecond429() {
        server.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(429)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests\","
                        + "\"parameters\":{\"retry_after\":1}}")));

        assertThatThrownBy(() -> client().send("12345", null, null, "안녕하세요", false))
                .isInstanceOf(TelegramClient.TelegramRateLimited.class);
        server.verify(2, postRequestedFor(urlPathEqualTo("/bottest-token/sendMessage")));
    }

    @Test
    @DisplayName("retry_after가 너무 길면 기다리지 않고 올린다 — 답 하나에 몇 분을 붙들지 않는다")
    void givesUpOnLongRetryAfter() {
        server.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(429)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests\","
                        + "\"parameters\":{\"retry_after\":3600}}")));

        assertThatThrownBy(() -> client().send("12345", null, null, "안녕하세요", false))
                .isInstanceOf(TelegramClient.TelegramRateLimited.class);
        server.verify(1, postRequestedFor(urlPathEqualTo("/bottest-token/sendMessage")));
    }

    @Test
    @DisplayName("4xx도 사유를 읽어 올린다 — 기본 예외 메시지만으로는 무엇이 틀렸는지 모른다")
    void carriesDescriptionOnHttpError() {
        server.stubFor(post(anyUrl()).willReturn(aResponse()
                .withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":false,\"error_code\":400,"
                        + "\"description\":\"Bad Request: message thread not found\"}")));

        assertThatThrownBy(() -> client().send("12345", 3, null, "안녕하세요", false))
                .hasMessageContaining("message thread not found");
    }

    @Test
    @DisplayName("4xx 거절은 좁은 타입으로 던진다 — 브레이커가 그것만 골라 뺄 수 있어야 한다")
    void throwsANarrowTypeForClientErrors() {
        server.stubFor(post(anyUrl()).willReturn(aResponse()
                .withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":false,\"error_code\":400,"
                        + "\"description\":\"Bad Request: can't parse entities\"}")));

        assertThatThrownBy(() -> client().send("12345", 3, null, "<b>안녕", false))
                .isInstanceOf(TelegramClient.TelegramRejected.class);
    }

    @Test
    @DisplayName("5xx로 온 ok:false는 거절이 아니다 — 텔레그램 장애는 브레이커가 세야 한다")
    void serverErrorIsNotAClientRejection() {
        server.stubFor(post(anyUrl()).willReturn(aResponse()
                .withStatus(500)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":false,\"error_code\":500,\"description\":\"Internal Server Error\"}")));

        assertThatThrownBy(() -> client().send("12345", 3, null, "안녕", false))
                .isInstanceOf(TelegramClient.TelegramException.class)
                .isNotInstanceOf(TelegramClient.TelegramRejected.class);
    }

    @Test
    @DisplayName("연결이 거부되면 「닿지 못함」이다 — 요청이 나가기 전이라 다시 보내도 두 번 가지 않는다")
    void classifiesAConnectionRefusalAsUnreachable() {
        TelegramClient unreachable = new TelegramClient(RestClient.builder(), TestProperties.builder()
                .telegramBaseUrl("http://localhost:1").botToken("test-token")
                .chatId("default-chat").noticeTopicId("3").telegramMinInterval(Duration.ZERO)
                .build());

        assertThatThrownBy(() -> unreachable.send("12345", null, null, "안녕하세요", false))
                .isInstanceOf(TelegramClient.TelegramUnavailable.class)
                .cause().cause().isInstanceOf(ConnectException.class);
    }

    @Test
    @DisplayName("실패 메시지와 원인 사슬에 봇 토큰이 없다 — RestClient 예외 메시지에는 토큰이 든 URL이 그대로 실린다")
    void neverLeaksTheBotTokenInFailures() {
        TelegramClient unreachable = new TelegramClient(RestClient.builder(), TestProperties.builder()
                .telegramBaseUrl("http://localhost:1").botToken("secret-bot-token")
                .chatId("default-chat").noticeTopicId("3").telegramMinInterval(Duration.ZERO)
                .build());
        server.stubFor(post(anyUrl()).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        Throwable refused = org.assertj.core.api.Assertions.catchThrowable(
                () -> unreachable.send("12345", null, null, "안녕하세요", false));
        TelegramClient reset = new TelegramClient(RestClient.builder(), TestProperties.builder()
                .telegramBaseUrl(server.baseUrl()).botToken("secret-bot-token")
                .chatId("default-chat").noticeTopicId("3").telegramMinInterval(Duration.ZERO)
                .build());
        Throwable unknown = org.assertj.core.api.Assertions.catchThrowable(
                () -> reset.send("12345", null, null, "안녕하세요", false));

        for (Throwable thrown : java.util.List.of(refused, unknown)) {
            assertThat(thrown).isNotNull();
            for (Throwable e = thrown; e != null; e = e.getCause() == e ? null : e.getCause()) {
                assertThat(String.valueOf(e.getMessage())).as("%s의 메시지", e.getClass().getSimpleName())
                        .doesNotContain("secret-bot-token");
            }
        }
        assertThat(refused).isInstanceOf(TelegramClient.TelegramUnavailable.class);
        assertThat(unknown).isInstanceOf(TelegramClient.TelegramUnknownOutcome.class);
    }

    @Test
    @DisplayName("요청을 쓴 뒤 연결이 끊기면 「닿았는지 모름」이다 — 다시 보내면 구독자 전원에게 두 번 갈 수 있다")
    void classifiesAResetAfterSendingAsUnknownOutcome() {
        server.stubFor(post(anyUrl()).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        assertThatThrownBy(() -> client().send("12345", null, null, "안녕하세요", false))
                .isInstanceOf(TelegramClient.TelegramUnknownOutcome.class)
                .as("TelegramException 계열이 아니어야 재시도 목록(TelegramUnavailable)에 안 걸린다")
                .isNotInstanceOf(TelegramClient.TelegramException.class)
                .hasMessageContaining("전달됐을 수");
    }

    @Test
    @DisplayName("응답을 기다리다 타임아웃이 나도 「닿았는지 모름」이다 — 사유는 FailureReason이 「타임아웃」으로 읽는다")
    void classifiesAReadTimeoutAsUnknownOutcome() {
        // 지연(2초)이 타임아웃(300ms)보다 넉넉히 길면 된다 — 시간을 재는 단언은 없다
        server.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":true}").withFixedDelay(2_000)));
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory();
        factory.setReadTimeout(Duration.ofMillis(300));
        TelegramClient slow = new TelegramClient(RestClient.builder().requestFactory(factory),
                properties("3", Duration.ZERO));

        assertThatThrownBy(() -> slow.send("12345", null, null, "안녕하세요", false))
                .isInstanceOf(TelegramClient.TelegramUnknownOutcome.class)
                .satisfies(e -> assertThat(FailureReason.of(e)).contains("타임아웃"));
    }

    @Test
    @DisplayName("200인데 본문이 비어도 「닿았는지 모름」이다 — 텔레그램이 받았는데 답만 잃은 것일 수 있다")
    void classifiesAnEmptyOkResponseAsUnknownOutcome() {
        server.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(200)));

        assertThatThrownBy(() -> client().send("12345", null, null, "안녕하세요", false))
                .isInstanceOf(TelegramClient.TelegramUnknownOutcome.class);
    }

    @Test
    @DisplayName("getChat으로 방이 포럼인지 확인한다 — 기동 시 자가진단이 이걸 쓴다")
    void readsChatInfo() {
        server.stubFor(post(anyUrl()).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":true,\"result\":{\"id\":-1001,\"type\":\"supergroup\","
                        + "\"title\":\"경제 도우미\",\"is_forum\":true}}")));

        assertThat(client().chatInfo()).get()
                .extracting(TelegramClient.ChatInfo::title, TelegramClient.ChatInfo::isForum)
                .containsExactly("경제 도우미", true);
    }

    @Test
    @DisplayName("채팅방을 못 찾아도 예외를 올리지 않는다 — 진단이 앱을 죽이면 본말전도다")
    void chatInfoSwallowsFailure() {
        server.stubFor(post(anyUrl()).willReturn(aResponse()
                .withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":false,\"error_code\":400,\"description\":\"chat not found\"}")));

        assertThat(client().chatInfo()).isEmpty();
    }

    @Test
    @DisplayName("봇 이름은 getMe로 한 번 받아 기억한다")
    void remembersBotUsername() {
        server.stubFor(post(anyUrl()).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"ok\":true,\"result\":{\"id\":1,\"is_bot\":true,\"username\":\"economy_helper_bot\"}}")));
        TelegramClient client = client();

        assertThat(client.botUsername()).contains("economy_helper_bot");
        assertThat(client.botUsername()).contains("economy_helper_bot");
        server.verify(1, postRequestedFor(urlPathEqualTo("/bottest-token/getMe")));
    }

    @Test
    @DisplayName("getMe가 실패하면 잠깐은 다시 묻지 않는다 — 웹훅마다 getMe가 한 번씩 더 나가던 것")
    void remembersBotUsernameFailureBriefly() {
        server.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(502)));
        TelegramClient client = client();

        assertThat(client.botUsername()).isEmpty();
        assertThat(client.botUsername()).isEmpty();
        server.verify(1, postRequestedFor(urlPathEqualTo("/bottest-token/getMe")));
    }

    @Test
    @DisplayName("실패를 굳히지는 않는다 — 기다린 뒤에는 다시 묻는다")
    void asksAgainForBotUsernameAfterTheBackoff() {
        server.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(502)));
        TelegramClient client = new TelegramClient(RestClient.builder(),
                properties("3", Duration.ZERO), Duration.ZERO);

        assertThat(client.botUsername()).isEmpty();
        assertThat(client.botUsername()).isEmpty();
        server.verify(2, postRequestedFor(urlPathEqualTo("/bottest-token/getMe")));
    }

    private TelegramClient client() {
        return client(Duration.ZERO);
    }

    private TelegramClient client(Duration minInterval) {
        return new TelegramClient(RestClient.builder(), properties("3", minInterval));
    }

    private EconomyHelperProperties properties(
            String noticeTopicId, Duration minInterval) {
        return TestProperties.builder()
                .telegramBaseUrl(server.baseUrl()).botToken("test-token")
                .chatId("default-chat").noticeTopicId(noticeTopicId)
                .telegramMinInterval(minInterval)
                .build();
    }

    @Test
    @DisplayName("같은 방의 두 통은 발송 시작이 간격 이상 벌어진다 — 초당 한 통 권고를 클라이언트가 지킨다")
    void pacesConsecutiveMessagesToTheSameChat() {
        TelegramClient paced = client(Duration.ofMillis(400));

        long started = System.nanoTime();
        paced.send("12345", null, null, "첫 통", false);
        paced.send("12345", null, null, "둘째 통", false);
        paced.sendPhoto("12345", null, null, new byte[] {1}, "사진");

        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .as("셋째 통의 시작은 첫 통에서 간격 두 배 뒤다")
                .isGreaterThanOrEqualTo(Duration.ofMillis(800));
    }

    @Test
    @DisplayName("429 뒤에 다시 보낸 통도 간격을 센다 — 바로 다음 통이 그 뒤에 붙어 나가 429를 또 맞던 것")
    void pacesTheMessageAfterA429Resend() {
        server.stubFor(post(anyUrl()).inScenario("429-paced").whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(429)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"ok\":false,\"error_code\":429,\"description\":\"Too Many Requests: retry after 1\","
                                + "\"parameters\":{\"retry_after\":1}}"))
                .willSetStateTo("waited"));
        server.stubFor(post(anyUrl()).inScenario("429-paced").whenScenarioStateIs("waited")
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"ok\":true}")));
        TelegramClient paced = client(Duration.ofMillis(600));

        paced.send("12345", null, null, "첫 통", false);
        paced.send("12345", null, null, "둘째 통", false);

        java.util.List<com.github.tomakehurst.wiremock.verification.LoggedRequest> sent =
                server.findAll(postRequestedFor(urlPathEqualTo("/bottest-token/sendMessage")));
        assertThat(sent).hasSize(3);
        long resend = sent.get(1).getLoggedDate().getTime();
        long next = sent.get(2).getLoggedDate().getTime();
        assertThat(next - resend)
                .as("다시 보낸 통도 그 방의 발송 시작이다 — 다음 통은 그로부터 간격 뒤에 나가야 한다")
                .isGreaterThanOrEqualTo(550);
    }

    @Test
    @DisplayName("간격을 기다리다 인터럽트되면 보내지 않고 던진다 — 종료 중 남은 통이 연달아 나가면 429를 우리가 만든다")
    void refusesToSendWhenInterruptedWhilePacing() {
        TelegramClient paced = client(Duration.ofSeconds(2));
        paced.send("12345", null, null, "첫 통", false);

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> paced.send("12345", null, null, "둘째 통", false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("중단");
        } finally {
            assertThat(Thread.interrupted()).as("인터럽트 플래그는 삼키지 않고 되살린다").isTrue();
        }
        assertThat(server.findAll(postRequestedFor(anyUrl()))).as("둘째 통은 나가지 않았다").hasSize(1);
    }

    @Test
    @DisplayName("다른 방으로 가는 통은 서로 기다리지 않는다 — 권고가 방 단위다")
    void neverPacesAcrossChats() {
        TelegramClient paced = client(Duration.ofSeconds(3));

        long started = System.nanoTime();
        paced.send("12345", null, null, "이 방", false);
        paced.send("67890", null, null, "저 방", false);

        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .as("두 방이면 간격을 한 번도 기다리지 않는다")
                .isLessThan(Duration.ofSeconds(3));
    }

    @Test
    @DisplayName("빈 사진은 간격도 쓰지 않는다 — 보내지 않는 것에 줄을 세울 이유가 없다")
    void emptyPhotoNeitherSendsNorPaces() {
        TelegramClient paced = client(Duration.ofSeconds(3));

        long started = System.nanoTime();
        paced.sendPhoto("12345", null, null, new byte[0], "없는 사진");
        paced.send("12345", null, null, "글", false);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
        assertThat(server.findAll(postRequestedFor(anyUrl()))).hasSize(1);
    }

    @Test
    @DisplayName("자를 때 태그를 깨뜨리지 않는다 — HTML 모드에서는 메시지 전체가 거절된다")
    void truncationNeverBreaksTags() {
        // 상한 근처에서 <b>가 열린 채 끊기고, 그 뒤에 태그 조각이 남는 모양
        String longBody = "가".repeat(4090);
        String truncated = HtmlTruncator.truncate("<b>" + longBody + "</b><a href=\"x\">링크</a>", 4096);

        assertThat(truncated).endsWith("…</b>");
        assertThat(count(truncated, "<b>")).as("여는 태그와 닫는 태그 수가 맞아야 한다")
                .isEqualTo(count(truncated, "</b>"));
        assertThat(truncated.lastIndexOf('<')).as("태그 조각이 남으면 파싱이 깨진다")
                .isLessThan(truncated.lastIndexOf('>'));
    }

    @Test
    @DisplayName("태그가 열린 채 잘려도 4,096자를 넘지 않는다 — 넘기면 텔레그램이 통째로 거절한다")
    void neverExceedsTheLimitEvenAfterClosingTags() {
        // 뉴스 통의 실제 모양이다. 자른 뒤 닫는 태그를 더 붙이는 몫까지 예산에 넣지 않으면
        // 4,117자가 나가 400으로 통째로 유실된다
        String newsShaped = "<a href=\"https://example.com/a\"><b>제목</b></a>\n\n<blockquote>"
                + "가".repeat(5000);

        String truncated = HtmlTruncator.truncate(newsShaped, 4096);

        assertThat(truncated.length()).isLessThanOrEqualTo(4096);
        assertThat(truncated).endsWith("</blockquote>");
    }

    @Test
    @DisplayName("서로게이트 쌍을 쪼개지 않는다 — 등락률 이모지가 보조 평면 문자다")
    void neverSplitsASurrogatePair() {
        // 🔴(U+1F534)가 자를 경계에 놓이게 만든다. 쪼개면 깨진 문자가 나간다
        String body = "가".repeat(4094) + "🔴" + "나".repeat(100);

        String truncated = HtmlTruncator.truncate(body, 4096);

        assertThat(truncated.length()).isLessThanOrEqualTo(4096);
        // 고아 서로게이트가 하나도 남지 않았는가 — 쌍을 이루지 못한 하이 서로게이트를 찾는다
        boolean orphan = false;
        for (int i = 0; i < truncated.length(); i++) {
            if (Character.isHighSurrogate(truncated.charAt(i))
                    && (i + 1 >= truncated.length() || !Character.isLowSurrogate(truncated.charAt(i + 1)))) {
                orphan = true;
            }
        }
        assertThat(orphan).as("고아 서로게이트가 남으면 깨진 문자가 나간다").isFalse();
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }


    @Test
    @DisplayName("사진은 multipart로 나가고 파일 이름이 붙는다 — 없으면 파일 업로드로 안 받는다")
    void sendsPhotoAsMultipart() {
        client().sendPhoto("12345", 42, 7, new byte[] {(byte) 0x89, 'P', 'N', 'G'}, "환율 최근 14일");

        com.github.tomakehurst.wiremock.verification.LoggedRequest sent =
                server.findAll(postRequestedFor(urlPathEqualTo("/bottest-token/sendPhoto")))
                        .get(0);
        String body = sent.getBodyAsString();

        assertThat(sent.getHeader("Content-Type")).startsWith("multipart/form-data");
        assertThat(body).as("파일 이름이 없으면 텔레그램이 파일로 받지 않는다")
                .contains("filename=\"chart.png\"");
        assertThat(body).contains("환율 최근 14일");
        assertThat(body).contains("message_thread_id").contains("42");
        assertThat(body).contains("reply_to_message_id").contains("7");
    }

    @Test
    @DisplayName("토픽이 없으면 그 필드 자체가 없다 — null을 실으면 텔레그램이 거절한다")
    void omitsThreadIdFromPhotoWhenAbsent() {
        client().sendPhoto("12345", null, null, new byte[] {1, 2, 3}, "설명");

        String body = server.findAll(postRequestedFor(
                urlPathEqualTo("/bottest-token/sendPhoto"))).get(0).getBodyAsString();

        assertThat(body).doesNotContain("message_thread_id");
        assertThat(body).doesNotContain("reply_to_message_id");
    }

    @Test
    @DisplayName("빈 그림은 보내지 않는다 — 점이 하나뿐인 계열이 그렇다")
    void neverSendsAnEmptyPhoto() {
        client().sendPhoto("12345", null, null, new byte[0], "설명");
        client().sendPhoto("12345", null, null, null, "설명");

        server.verify(0, postRequestedFor(urlPathEqualTo("/bottest-token/sendPhoto")));
    }

    @Test
    @DisplayName("caption은 1024자에서 자른다 — 메시지 상한(4096)으로 자르면 400을 맞는다")
    void truncatesCaptionAtItsOwnLimit() {
        // ⚠️ 이 상한을 메시지와 같은 것으로 착각하면 사진이 통째로 안 나간다.
        //    4096자를 넘지 않으므로 truncate(text) 쪽으로는 안 걸리는 길이를 쓴다
        String tooLong = "가".repeat(2000);

        client().sendPhoto("12345", null, null, new byte[] {1}, tooLong);

        String body = server.findAll(postRequestedFor(
                urlPathEqualTo("/bottest-token/sendPhoto"))).get(0).getBodyAsString();
        int captionLength = captionOf(body).length();

        assertThat(captionLength)
                .as("caption이 1024자를 넘으면 텔레그램이 400으로 사진을 거절한다")
                .isLessThanOrEqualTo(1024);
        assertThat(captionLength).as("2000자가 1024 근처로 줄어야 한다").isGreaterThan(900);
    }

    /** multipart 본문에서 caption 파트의 값만 꺼낸다. */
    private static String captionOf(String multipart) {
        int marker = multipart.indexOf("name=\"caption\"");
        assertThat(marker).as("caption 파트가 없다").isGreaterThan(-1);
        int start = multipart.indexOf("\r\n\r\n", marker) + 4;
        int end = multipart.indexOf("\r\n--", start);
        return multipart.substring(start, end < 0 ? multipart.length() : end);
    }
}
