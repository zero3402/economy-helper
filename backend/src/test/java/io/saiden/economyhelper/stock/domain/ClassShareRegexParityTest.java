package io.saiden.economyhelper.stock.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 정규식을 글자 판별로 바꾼 뒤에도 클래스 주식 판정이 같다 — 옛 정규식은 비교용으로 여기에만 남긴다. */
class ClassShareRegexParityTest {

    private static final Pattern SHAPE = Pattern.compile("([A-Z]{1,5})[./-]([A-Z]{1,2})[?!.,]?");

    @Test
    @DisplayName("ClassShare.of는 옛 정규식과 같은 결과를 낸다")
    void matchesTheOldRegex() {
        List<String> inputs = new ArrayList<>(List.of("BRK.B", "brk/b?", "BRK..B", "BRK.BCD", "A-BC?", "ABCDEF.A",
                "BRK.B.", "BRK.B!!", ".B", "BRK.", "ıBM.A", "ſ.ss", "BF.Bß", ""));
        Random random = new Random(20261208L);
        String alphabet = "ABZabz./-?!,1 ıſß";
        for (int n = 0; n < 5000; n++) {
            StringBuilder text = new StringBuilder();
            int length = random.nextInt(10);
            for (int i = 0; i < length; i++) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            inputs.add(text.toString());
        }
        for (String input : inputs) {
            assertThat(ClassShare.of(input)).as(input).isEqualTo(old(input));
        }
    }

    private static Optional<ClassShare> old(String token) {
        Matcher matcher = SHAPE.matcher(token.toUpperCase(Locale.ROOT));
        return matcher.matches()
                ? Optional.of(new ClassShare(matcher.group(1), matcher.group(2)))
                : Optional.empty();
    }
}
