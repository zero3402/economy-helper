package io.saiden.economyhelper.shared.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 정규식을 글자 판별로 바꾼 뒤에도 <b>결과가 한 글자도 같다</b> — 캐시 키·종목 매칭이 이 결과에 기댄다.
 * 옛 정규식은 비교용으로 여기에만 남긴다.
 */
class QueryNormalizerRegexParityTest {

    private static final Pattern NOISE = Pattern.compile("[^0-9a-z가-힣]");
    private static final Pattern SEARCH_NOISE = Pattern.compile("[^0-9a-z가-힣&.\\-]");
    private static final Pattern EDGE_SYMBOLS = Pattern.compile("^[&.\\-]+|[&.\\-]+$");

    @Test
    @DisplayName("normalize·searchSurface는 옛 정규식과 같은 결과를 낸다 — 경계 글자와 무작위 입력")
    void matchesTheOldRegexes() {
        List<String> inputs = new ArrayList<>(List.of(
                "삼성전자 주가", "S&P 500", "AT&T", "U.S.", "-금리", "...", "&", "ㅋㅋ 비트코인", "Ｔｅｓｌａ",
                "brk.b?", "a\nb", "가힣", "😀emoji", "١٢٣", "  ", "-.&a.b&-"));
        Random random = new Random(20261208L);
        String alphabet = "aZ09가힣ㄱ &.-_?\n\t　 Ｔ١😀";
        for (int n = 0; n < 2000; n++) {
            StringBuilder text = new StringBuilder();
            int length = random.nextInt(12);
            for (int i = 0; i < length; i++) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            inputs.add(text.toString());
        }

        for (String input : inputs) {
            assertThat(QueryNormalizer.normalize(input)).as(input).isEqualTo(oldNormalize(input));
            assertThat(QueryNormalizer.searchSurface(input)).as(input).isEqualTo(oldSearchSurface(input));
        }
    }

    private static String oldNormalize(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String unified = Normalizer.normalize(text.strip(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return NOISE.matcher(unified).replaceAll("");
    }

    private static String oldSearchSurface(String token) {
        if (token == null || token.isBlank()) {
            return "";
        }
        String unified = Normalizer.normalize(token.strip(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        String kept = SEARCH_NOISE.matcher(unified).replaceAll("");
        return EDGE_SYMBOLS.matcher(kept).replaceAll("");
    }
}
