package io.saiden.economyhelper.shared.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CharsTest {

    @Test
    @DisplayName("공백은 유니코드 공백이다 — 전각 공백·NBSP·줄 구분자까지 한 칸으로 접는다")
    void collapsesUnicodeSpaces() {
        assertThat(Chars.collapseSpaces("  비트코인　 금리  ")).isEqualTo("비트코인 금리");
        assertThat(Chars.collapseSpaces("")).isEmpty();
        assertThat(Chars.words("\t a　b  c ")).containsExactly("a", "b", "c");
        assertThat(Chars.words("   ")).isEmpty();
    }

    @Test
    @DisplayName("숫자·영문은 ASCII만, 한글은 완성형만이다 — 아랍 숫자·전각·낱자모는 아니다")
    void classesAreNarrow() {
        assertThat(Chars.isAsciiDigit('٣')).isFalse();
        assertThat(Chars.isAsciiDigit('１')).isFalse();
        assertThat(Chars.isAsciiLetter('Ａ')).isFalse();
        assertThat(Chars.isHangulSyllable('ㄱ')).isFalse();
        assertThat(Chars.isHangulSyllable('힣')).isTrue();
    }

    @Test
    @DisplayName("keep·trim은 고른 글자만 남기고 앞뒤만 뗀다")
    void keepsAndTrims() {
        assertThat(Chars.keep("a-1 가!", c -> Chars.isAsciiLower(c) || Chars.isHangulSyllable(c))).isEqualTo("a가");
        assertThat(Chars.trim("..u.s..", c -> c == '.')).isEqualTo("u.s");
        assertThat(Chars.trim("...", c -> c == '.')).isEmpty();
    }
}
