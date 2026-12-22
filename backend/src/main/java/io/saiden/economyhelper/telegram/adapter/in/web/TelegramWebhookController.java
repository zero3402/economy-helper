package io.saiden.economyhelper.telegram.adapter.in.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.saiden.economyhelper.config.EconomyHelperProperties.Telegram;
import io.saiden.economyhelper.config.EconomyHelperProperties;
import io.saiden.economyhelper.shared.support.Concurrently;
import io.saiden.economyhelper.shared.support.FailureReason;
import io.saiden.economyhelper.telegram.adapter.out.TelegramClient;
import io.saiden.economyhelper.telegram.presentation.ChartImage;
import io.saiden.economyhelper.telegram.presentation.Charts;
import io.saiden.economyhelper.telegram.presentation.HelpFormatter;
import io.saiden.economyhelper.telegram.presentation.MessageLayout;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 텔레그램 웹훅 수신 — 명령({@link Command})을 받아 답한다.
 *
 * <p><b>처리가 어떻게 끝나든 200을 돌려준다</b>(시크릿 토큰이 다를 때만 403이다). 텔레그램은 비-200을 받으면 같은 업데이트를
 * 계속 재전송하는데, 우리 쪽 오류로 재시도 폭풍이 나면 복구가 더 어려워진다.
 * 실패는 사용자에게 메시지로 알리고 로그에 남긴다.
 *
 * <p><b>이 주소는 공개된다</b> — 텔레그램이 부르려면 인터넷에서 닿아야 한다. 그래서 두 겹으로 막는다.
 *
 * <ol>
 *   <li><b>{@code secret_token}</b> — {@code setWebhook}에 준 비밀값을 텔레그램이 헤더로
 *       되돌려준다. 없거나 다르면 403이다. 남이 우리 주소에 직접 쏘는 걸 막는다.
 *   <li><b>{@code chat_id} 허용</b> — 봇 이름을 아는 제3자는 <b>정상 경로로</b> 명령을 칠 수 있고
 *       그건 진짜 텔레그램이 보내는 요청이라 1번을 통과한다. 설정된 채팅방이 아니면 무시한다.
 * </ol>
 *
 * <p>FMP 무료 한도가 하루 250회라 남이 몇 분만 두드리면 그날 미국 시세가 죽는다 —
 * 막지 않으면 한도가 곧 가용성이 된다.
 */
@RestController
@RequestMapping("/telegram")
public class TelegramWebhookController {

    private static final Logger log = LoggerFactory.getLogger(TelegramWebhookController.class);

    private final CommandReplies replies;
    private final TelegramClient telegramClient;
    private final String webhookSecret;
    private final String allowedChatId;
    private final Integer searchTopicId;

    /**
     * 명령 처리를 옮겨 실을 곳.
     *
     * <p><b>텔레그램은 웹훅 응답을 기다린다.</b> {@code /news}는 피드 수집과 Gemini 번역을
     * 거쳐 수 초가 걸리는데, 그동안 200을 주지 않으면 텔레그램이 <b>같은 업데이트를 재전송</b>해
     * 답이 두 번 간다. 받자마자 200을 주고 답은 여기서 따로 보낸다.
     *
     * <p>테스트는 같은 스레드로 도는 실행기({@code Runnable::run})를 넣어 순서를 고정한다.
     */
    private final Executor replyExecutor;

    /** 이미 받은 {@code update_id} — 텔레그램이 다시 보낸 업데이트에 두 번 답하지 않는다. */
    private final ProcessedUpdates processedUpdates;

    public TelegramWebhookController(CommandReplies replies,
                                     TelegramClient telegramClient,
                                     @Qualifier("replyExecutor") Executor replyExecutor,
                                     ProcessedUpdates processedUpdates,
                                     EconomyHelperProperties properties) {
        Telegram telegram = properties.telegram();
        this.replyExecutor = replyExecutor;
        this.processedUpdates = processedUpdates;
        this.replies = replies;
        this.telegramClient = telegramClient;
        // 끝의 개행·공백은 설정이 이미 뗐다(EconomyHelperProperties.secret)
        this.webhookSecret = telegram.webhookSecret();
        this.allowedChatId = telegram.chatId();
        this.searchTopicId = TelegramClient.topicId(telegram.searchTopicId());

        // 비어 있으면 열어 둔다 — 로컬 실행과 테스트가 설정 없이 돌아야 하기 때문이다.
        // 대신 열려 있다는 사실을 기동 로그에 남긴다. 조용히 무방비인 것보다 낫다
        if (this.webhookSecret.isBlank()) {
            log.warn("[webhook] webhook-secret이 비어 있습니다 — 엔드포인트가 인증 없이 열립니다");
        }
        if (this.allowedChatId.isBlank()) {
            log.warn("[webhook] chat-id가 비어 있습니다 — 어느 채팅방에서든 명령이 동작합니다");
        }
    }

    @PostMapping("/webhook")
    public ResponseEntity<Void> onUpdate(
            @RequestHeader(value = "X-Telegram-Bot-Api-Secret-Token", required = false) String presentedSecret,
            @RequestBody Update update) {
        // 200-always 규약보다 먼저다. 그 규약은 *텔레그램이 보낸* 업데이트를 재시도 폭풍 없이
        // 소화하기 위한 것이고, secret이 틀린 요청은 정의상 텔레그램이 보낸 게 아니다.
        // 오히려 403이어야 getWebhookInfo의 last_error_message에 찍혀 설정이 어긋난 걸 눈으로 본다
        if (!secretMatches(presentedSecret)) {
            log.warn("[webhook] secret이 맞지 않는 요청을 거절했습니다");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        // 텔레그램이 같은 업데이트를 다시 보낸 것이다(우리 200이 닿지 못했다). 200으로 끝내야 더 안 보낸다
        if (update != null && !processedUpdates.firstTime(update.updateId())) {
            log.info("[webhook] update_id {}는 이미 받았습니다 — 다시 답하지 않습니다", update.updateId());
            return ResponseEntity.ok().build();
        }
        replyExecutor.execute(() -> {
            try {
                handle(update);
            } catch (Exception e) {
                log.error("웹훅 처리 실패: {}", e.toString(), e);
            }
        });
        return ResponseEntity.ok().build();
    }

    /**
     * 헤더로 돌아온 비밀값이 우리가 등록한 것과 같은가.
     *
     * <p>{@link MessageDigest#isEqual}을 쓴다 — {@code equals}는 첫 불일치에서 즉시 빠져나와
     * 비교 시간이 "몇 글자가 맞았는지"를 흘린다.
     */
    private boolean secretMatches(String presented) {
        if (webhookSecret.isBlank()) {
            return true;
        }
        if (presented == null) {
            return false;
        }
        return MessageDigest.isEqual(
                presented.getBytes(StandardCharsets.UTF_8), webhookSecret.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 그룹에서 {@code /help@다른봇}처럼 다른 봇을 부른 명령인가 — 그러면 답하지 않는다(모르는 명령 안내도).
     *
     * <p>우리 이름을 모르면({@code getMe} 실패) 가리지 않고 받는다 — 우리를 부른 명령을 놓치는 것보다
     * 남의 명령에 한 번 더 답하는 편이 덜 나쁘다. 이름이 안 붙은 명령은 묻지도 않는다.
     */
    private boolean addressedToAnotherBot(String text) {
        return CommandParser.mentionOf(text)
                .flatMap(mention -> telegramClient.botUsername().map(me -> !me.equalsIgnoreCase(mention)))
                .orElse(false);
    }

    private void handle(Update update) {
        Optional<Inbound> accepted = accepted(update);
        if (accepted.isEmpty()) {
            return;
        }
        Inbound inbound = accepted.get();
        if (addressedToAnotherBot(inbound.text())) {
            return;
        }

        Optional<ParsedCommand> parsed = CommandParser.parse(inbound.text());
        if (parsed.isEmpty()) {
            // '/'로 시작하는 오타에만 안내한다. 일반 대화는 조용히 무시해 그룹 채팅을 오염시키지 않는다
            if (CommandParser.isUnknownCommand(inbound.text())) {
                sendQuietly(inbound, HelpFormatter.unknownCommand(), false);
            }
            return;
        }
        ParsedCommand command = parsed.get();
        if (command.needsUsage()) {
            // 다른 답과 같은 자리에서 실패를 삼킨다 — 여기서 던지면 맨 바깥 그물이 「웹훅 처리 실패」로만 남긴다
            sendQuietly(inbound, HelpFormatter.usage(command.command()), false);
            return;
        }

        long startedAt = System.nanoTime();
        CommandReplies.Reply reply;
        try {
            reply = replies.to(command);
        } catch (RuntimeException e) {
            // ⚠️ 마지막 그물이다. 텔레그램은 이미 200을 받았으므로 재시도가 없고, 여기서
            //    로그만 남기면 사용자에게는 **아무 답도 안 간다**(docs/design.md 3.2).
            //    도달 가능한 예외가 실제로 있다: 브레이커 열림(CallNotPermittedException),
            //    Redis 장애로 인한 캐시 계층 예외, 렌더 중의 상태 오류
            log.error("[webhook] 채팅 {} · {}({}자) 답 만들기 실패: {}",
                    inbound.chatId(), command.command().token(), inbound.text().length(), e.toString(), e);
            sendQuietly(inbound, MessageLayout.unavailable(command.command()), false);
            return;
        }
        deliver(inbound, reply);

        // 성공 경로에 유일하게 남는 줄이다 — 토픽 번호(SEARCH_TOPIC_ID가 비었을 때 여기서만
        // 보인다)·소요 시간·명령. 사용자 원문도 답 본문도 남기지 않는다 — 검색어가 곧 그룹 대화라
        // (CacheErrorConfig가 키를 안 남기는 것과 같은 이유) 명령 이름과 글자 수만 적는다
        log.info("[webhook] 채팅 {} 토픽 {} · {}({}자) → {}초", inbound.chatId(), inbound.topicId(),
                command.command().token(), inbound.text().length(),
                String.format("%.1f", (System.nanoTime() - startedAt) / 1_000_000_000.0));
    }

    /**
     * 물어본 토픽으로, 그 글에 답글로 보낸다 — 글 전부, 그다음 사진.
     *
     * <p>⚠️ <b>차트 조회를 글 발송과 겹친다</b>(순서는 그대로 글 다음 사진). 글이 나간 뒤에 조회를 시작하면
     * 그 시간이 발송 간격 위에 얹혀 글과 사진 사이가 1.0초에서 2.4초까지 벌어졌다(실측 2026-09-08).
     * 같은 방에 초당 한 통은 {@code TelegramClient}가 지킨다.
     *
     * <p>⚠️ 실행기를 try-with-resources로 닫는다 — 닫지 않으면 요청마다 하나가 남는다.
     */
    private void deliver(Inbound inbound, CommandReplies.Reply reply) {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Optional<ChartImage>> pending =
                    reply.chart() == null ? null : executor.submit(reply.chart()::get);
            for (String part : reply.texts()) {
                // 통마다 따로 실패한다 — 한 통이 던져도 다음 통은 시도한다
                sendQuietly(inbound, part, reply.preview());
            }
            if (pending != null) {
                chartOf(pending).ifPresent(image -> sendChartQuietly(inbound, image));
            }
        }
    }

    /**
     * 받을 업데이트인가 — 널·채팅방·토픽 검증. <b>걸러낸 것은 답하지 않고 조용히 끝낸다.</b>
     *
     * <p>답하면 봇이 살아 있다는 걸 확인해 주고 발송 한 번을 쓴다. 대신 번호를 로그에 남긴다 —
     * 설정할 값을 거기서 그대로 읽는다.
     */
    private Optional<Inbound> accepted(Update update) {
        if (update == null || update.message() == null || update.message().chat() == null) {
            return Optional.empty();
        }
        Message message = update.message();
        String chatId = String.valueOf(message.chat().id());
        // 포럼이 아닌 방과 General 토픽에서는 이 필드가 아예 오지 않는다 → null
        Integer topicId = message.messageThreadId();
        if (!allowedChatId.isBlank() && !allowedChatId.equals(chatId)) {
            log.info("[webhook] 허용되지 않은 채팅 {} (토픽 {}) — 무시합니다. TELEGRAM_CHAT_ID를 확인하세요",
                    chatId, topicId);
            return Optional.empty();
        }
        if (searchTopicId != null && !searchTopicId.equals(topicId)) {
            log.info("[webhook] 채팅 {}의 토픽 {}은 명령을 받지 않습니다 — TELEGRAM_SEARCH_TOPIC_ID를 확인하세요",
                    chatId, topicId);
            return Optional.empty();
        }
        // 답을 이 명령에 답글로 단다 — 여럿이 동시에 검색해도 어느 물음의 답인지 확정된다
        return Optional.of(new Inbound(chatId, topicId, message.messageId(), message.text()));
    }

    /** 검증을 통과한 명령 하나 — 어느 방·어느 토픽·어느 글에 답할지와 본문. */
    private record Inbound(String chatId, Integer topicId, Integer replyTo, String text) {}

    /**
     * 겹쳐 둔 차트 조회의 결과 — <b>실패는 빈 값이고 글은 이미 갔다.</b>
     *
     * <p>{@code Charts.of}가 이미 {@code RuntimeException}을 삼켜 빈 값으로 주지만, 겹치면서
     * 생기는 실패가 둘 더 있다 — 인터럽트와 {@code Error}다. 인터럽트는 플래그를 되살리고
     * 넘어간다(종료 신호이지 차트의 문제가 아니다). {@code Error}는 그대로 올린다:
     * {@code Concurrently.await}가 {@code OutOfMemoryError}를 「이 출처 실패」로 만들지 않는 것과
     * 같은 판단이다.
     */
    private Optional<ChartImage> chartOf(Future<Optional<ChartImage>> pending) {
        try {
            return pending.get();
        } catch (InterruptedException e) {
            // 종료 신호다 — 플래그를 되살리고 사진만 뺀다. 글은 이미 갔다
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error error) {
                // OutOfMemoryError를 「차트 실패」로 삼키지 않는다 — Concurrently.await와 같은 판단이다
                throw error;
            }
            log.info("[webhook] 차트 조회 실패 — 값은 이미 나갔습니다: {}",
                    FailureReason.of(cause instanceof RuntimeException runtime ? runtime : e));
            return Optional.empty();
        }
    }

    /**
     * 차트 한 장 — <b>실패해도 답이 이미 나갔다.</b>
     *
     * <p>글이 먼저 나가므로 사진이 실패해도 사용자는 값을 받았다. 그래서 여기서 던지지 않고
     * 로그만 남긴다 — 차트는 보충이지 답이 아니다({@code WeatherService}가 강수 시각을
     * 다루는 방식과 같은 자리다).
     */
    private void sendChartQuietly(Inbound inbound, ChartImage chart) {
        try {
            telegramClient.sendPhoto(inbound.chatId(), inbound.topicId(), inbound.replyTo(),
                    chart.png(), chart.caption());
        } catch (RuntimeException e) {
            log.warn("[webhook] 차트 발송 실패 — 값은 이미 나갔습니다: {}", FailureReason.of(e));
        }
    }

    /**
     * 한 통을 보낸다 — <b>실패해도 다음 통을 막지 않는다.</b>
     *
     * <p>여기서 던지면 남은 통이 통째로 사라지고, 사용자는 왜 답이 중간에 끊겼는지 알 수 없다.
     * {@code DailyDigestJob}이 통마다 실패를 삼키는 것과 같은 규칙이다.
     */
    private void sendQuietly(Inbound inbound, String text, boolean preview) {
        try {
            telegramClient.send(inbound.chatId(), inbound.topicId(), inbound.replyTo(), text, preview);
        } catch (RuntimeException e) {
            log.error("[webhook] 채팅 {} 발송 실패: {}", inbound.chatId(), e.toString());
        }
    }

    // --- 텔레그램 Update 스키마 (필요한 필드만) ---

    /**
     * @param updateId 텔레그램이 업데이트마다 매기는 번호 — 재전송을 가리는 열쇠다({@link ProcessedUpdates})
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Update(@JsonProperty("update_id") Long updateId, Message message) {}

    /**
     * <b>{@code @JsonProperty}가 필요하다.</b> 이 프로젝트는 전역 snake_case 전략을 쓰지 않아
     * 이름이 다른 필드는 하나씩 짚어 줘야 한다.
     *
     * @param messageId 이 명령 메시지의 번호. <b>답을 여기에 답글로 단다</b> — 그룹에서 여럿이
     *                  동시에 검색하면 답이 누구 것인지 알 수 없고, {@code /news}는 여러 통으로
     *                  쪼개져 특히 섞인다
     * @param messageThreadId <b>선택 필드다</b> — 포럼 슈퍼그룹의 토픽 메시지에만 붙고
     *                  General 토픽과 일반 방에서는 아예 오지 않는다({@code null})
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Message(Chat chat, String text,
                          @JsonProperty("message_id") Integer messageId,
                          @JsonProperty("message_thread_id") Integer messageThreadId) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Chat(long id) {}
}
