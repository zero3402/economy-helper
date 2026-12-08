package io.saiden.economyhelper.shared.support;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

/**
 * 글자 단위 판별과 자르기 — 정규식 대신 쓴다.
 *
 * <p><b>왜 정규식을 쓰지 않는가.</b> Java 정규식의 {@code \s}·{@code \d}·{@code \b}는 기본이 <b>ASCII 전용</b>이라
 * 읽는 사람의 예상과 다르게 돈다 — 전각 공백(U+3000)이 낀 {@code 비트코인　금리}가 한 낱말이 되고,
 * 전각 숫자 {@code １０일 뒤}가 「N일 뒤」로 안 읽혔다. 여기서는 무엇을 받는지가 메서드 이름에 그대로 적힌다.
 *
 * <ul>
 *   <li><b>공백</b>은 유니코드 공백이다({@link #isSpace}) — 줄바꿈·탭·전각 공백·NBSP까지
 *   <li><b>숫자·영문</b>은 ASCII만이다 — {@code Character.isDigit}는 아랍 숫자(٣)·전각 숫자를 받아
 *       {@code BigDecimal}·티커의 뜻이 바뀐다. 전각은 부르는 쪽이 NFKC로 먼저 접는다
 *   <li><b>한글</b>은 완성형 음절(U+AC00–U+D7A3)만이다 — 낱자모(ㄱ·ㅏ)는 아니다
 * </ul>
 */
public final class Chars {

    private static final char FIRST_SYLLABLE = '가';
    private static final char LAST_SYLLABLE = '힣';

    private Chars() {
    }

    /** {@code 0}–{@code 9}. */
    public static boolean isAsciiDigit(int c) {
        return c >= '0' && c <= '9';
    }

    /** {@code a}–{@code z}. */
    public static boolean isAsciiLower(int c) {
        return c >= 'a' && c <= 'z';
    }

    /** {@code A}–{@code Z}. */
    public static boolean isAsciiUpper(int c) {
        return c >= 'A' && c <= 'Z';
    }

    /** ASCII 영문자. */
    public static boolean isAsciiLetter(int c) {
        return isAsciiLower(c) || isAsciiUpper(c);
    }

    /** 한글 완성형 음절(가–힣). */
    public static boolean isHangulSyllable(int c) {
        return c >= FIRST_SYLLABLE && c <= LAST_SYLLABLE;
    }

    /** 유니코드 공백 — 줄바꿈·탭({@code isWhitespace})과 NBSP·전각 공백({@code isSpaceChar}) 모두. */
    public static boolean isSpace(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    /** {@code keep}이 참인 글자만 남긴다. */
    public static String keep(String text, IntPredicate keep) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (keep.test(c)) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** 앞뒤에서 {@code edge}가 참인 글자를 떼어 낸다(가운데는 둔다). */
    public static String trim(String text, IntPredicate edge) {
        int from = 0;
        int to = text.length();
        while (from < to && edge.test(text.charAt(from))) {
            from++;
        }
        while (to > from && edge.test(text.charAt(to - 1))) {
            to--;
        }
        return text.substring(from, to);
    }

    /** 공백 덩어리를 한 칸으로 줄이고 앞뒤 공백을 뗀다. */
    public static String collapseSpaces(String text) {
        StringBuilder out = new StringBuilder(text.length());
        boolean pendingSpace = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isSpace(c)) {
                pendingSpace = !out.isEmpty();
                continue;
            }
            if (pendingSpace) {
                out.append(' ');
                pendingSpace = false;
            }
            out.append(c);
        }
        return out.toString();
    }

    /** 공백으로 가른 낱말들 — 빈 낱말은 없다. */
    public static List<String> words(String text) {
        List<String> words = new ArrayList<>();
        int start = -1;
        for (int i = 0; i <= text.length(); i++) {
            boolean boundary = i == text.length() || isSpace(text.charAt(i));
            if (boundary && start >= 0) {
                words.add(text.substring(start, i));
                start = -1;
            } else if (!boundary && start < 0) {
                start = i;
            }
        }
        return words;
    }

    /** {@code from}부터 공백을 건너뛴 첫 자리. 끝까지 공백이면 {@code text.length()}. */
    public static int skipSpaces(String text, int from) {
        int i = from;
        while (i < text.length() && isSpace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    /** {@code from}부터 {@code run}이 참인 글자가 이어지는 끝(배타). */
    public static int skipWhile(String text, int from, IntPredicate run) {
        int i = from;
        while (i < text.length() && run.test(text.charAt(i))) {
            i++;
        }
        return i;
    }
}
