package io.saiden.economyhelper.telegram.adapter.out;

import static org.assertj.core.api.Assertions.assertThat;

import io.saiden.economyhelper.digest.application.port.out.DigestMessage;
import io.saiden.economyhelper.digest.application.port.out.DigestNotifier.Delivery;
import io.saiden.economyhelper.fx.domain.FxRate;
import io.saiden.economyhelper.fx.domain.FxSource;
import io.saiden.economyhelper.news.domain.NewsCategory;
import io.saiden.economyhelper.news.domain.NewsItem;
import io.saiden.economyhelper.shared.domain.DailyBar;
import io.saiden.economyhelper.shared.domain.Price;
import io.saiden.economyhelper.testsupport.RecordingTelegram;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TelegramDigestNotifierTest {

    private static final Instant NOW = Instant.parse("2026-08-18T00:00:00Z");
    private static final List<DailyBar> BARS = List.of(
            new DailyBar(LocalDate.of(2026, 8, 17), new BigDecimal("6801.20")),
            new DailyBar(LocalDate.of(2026, 8, 18), new BigDecimal("6869.83")));

    @Test
    @DisplayName("차트 한 장이 실패해도 남은 차트는 나가고 통은 성공이다 — 보충은 폴백이 아니다")
    void oneFailedChartDoesNotFailTheSection() {
        RecordingTelegram telegram = new RecordingTelegram() {
            @Override
            public void sendPhoto(byte[] png, String caption) {
                if (caption.contains("둘째")) {
                    throw new IllegalStateException("telegram 500");
                }
                super.sendPhoto(png, caption);
            }
        };
        DigestMessage message = new DigestMessage.Fx(
                new FxRate(new Price(new BigDecimal("1415")), null, FxSource.KEXIM, NOW));
        List<DigestMessage.Chart> charts = List.of(
                new DigestMessage.Chart("첫째", null, () -> BARS),
                new DigestMessage.Chart("둘째", null, () -> BARS),
                new DigestMessage.Chart("셋째", null, () -> BARS));

        Delivery delivery = new TelegramDigestNotifier(telegram).send(message, charts, () -> { }, () -> { });

        assertThat(delivery.delivered()).isTrue();
        assertThat(delivery.failure()).isNull();
        assertThat(telegram.captions).hasSize(2);
        assertThat(telegram.captions.get(0)).contains("첫째");
        assertThat(telegram.captions.get(1)).contains("셋째");
    }

    @Test
    @DisplayName("코인 뉴스가 거절돼도 경제 뉴스는 나간다 — 실패는 결과에 남는다")
    void oneRejectedNewsItemDoesNotDropTheRest() {
        RecordingTelegram telegram = new RecordingTelegram("코인 기사");
        DigestMessage message = new DigestMessage.News(List.of(
                news(NewsCategory.ECONOMY, "경제 기사"), news(NewsCategory.CRYPTO, "코인 기사")));
        int[] delivered = {0};

        Delivery delivery = new TelegramDigestNotifier(telegram).send(message, List.of(), () -> delivered[0]++, () -> { });

        assertThat(telegram.sent).singleElement().asString().contains("경제 기사");
        assertThat(delivered[0]).isEqualTo(1);
        assertThat(delivery.delivered()).isTrue();
        assertThat(delivery.failure()).as("나간 것과 빠진 것을 함께 알린다").isNotNull();
    }

    @Test
    @DisplayName("닿았는지 모르는 실패는 그 자리에서 알린다 — 모아서 돌려주면 다음 글의 Error에 기록이 사라진다")
    void reportsAnUnknownOutcomeImmediately() {
        RecordingTelegram telegram = new RecordingTelegram() {
            private int calls;

            @Override
            public void send(String text) {
                if (++calls == 1) {
                    throw new TelegramClient.TelegramUnknownOutcome("읽기 타임아웃", null);
                }
                super.send(text);
            }
        };
        DigestMessage message = new DigestMessage.News(List.of(
                news(NewsCategory.CRYPTO, "코인 기사"), news(NewsCategory.ECONOMY, "경제 기사")));
        List<String> events = new java.util.ArrayList<>();

        Delivery delivery = new TelegramDigestNotifier(telegram).send(message, List.of(),
                () -> events.add("나감"), () -> events.add("모름"));

        assertThat(events).as("첫 통의 「모름」이 둘째 통의 「나감」보다 먼저 기록된다").containsExactly("모름", "나감");
        assertThat(delivery.uncertain()).isTrue();
        assertThat(delivery.delivered()).isTrue();
    }

    @Test
    @DisplayName("글이 하나도 안 나갔으면 차트도 보내지 않는다 — 무엇의 그림인지 모를 사진만 가고, 재발송 때 또 간다")
    void sendsNoChartsWhenNoTextWentOut() {
        RecordingTelegram telegram = new RecordingTelegram("USD");
        DigestMessage message = new DigestMessage.Fx(
                new FxRate(new Price(new BigDecimal("1415")), null, FxSource.KEXIM, NOW));
        List<DigestMessage.Chart> charts = List.of(new DigestMessage.Chart("첫째", null, () -> BARS));

        Delivery delivery = new TelegramDigestNotifier(telegram).send(message, charts, () -> { }, () -> { });

        assertThat(delivery.delivered()).isFalse();
        assertThat(delivery.failure()).isNotNull();
        assertThat(telegram.captions).isEmpty();
    }

    private static NewsItem news(NewsCategory category, String title) {
        return new NewsItem(category, "CNBC", title, "본문", "https://example.com/" + title.hashCode(), NOW, true);
    }
}
