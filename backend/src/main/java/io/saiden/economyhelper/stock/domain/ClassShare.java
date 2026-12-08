package io.saiden.economyhelper.stock.domain;

import io.saiden.economyhelper.shared.support.Chars;
import java.util.Locale;
import java.util.Optional;

/**
 * 클래스 주식 티커 — 티커 1~5자 + 구분자 + 클래스 1~2자({@code BRK.B}·{@code bf-b}·{@code BRK/B}).
 *
 * <p>검색({@code StockService})과 KIS 어댑터가 <b>같은 판정</b>을 쓴다. 두 벌이면 한쪽만 대문자를
 * 요구해, LLM이 소문자로 넘긴 {@code brk.b}가 KIS 표기로 안 바뀌고 빈손이 된다.
 *
 * @param ticker 대문자 티커({@code BRK})
 * @param klass  대문자 클래스({@code B})
 */
public record ClassShare(String ticker, String klass) {

    private static final int MAX_TICKER = 5;
    private static final int MAX_CLASS = 2;
    private static final String SEPARATORS = "./-";
    /** 끝에 붙은 물음표 같은 군더더기 하나는 허용한다({@code BRK.B?}). */
    private static final String TRAILING = "?!.,";

    /** 토큰 하나가 클래스 주식 모양이면 그것. 대소문자는 가리지 않는다. */
    public static Optional<ClassShare> of(String token) {
        // 대문자로 먼저 바꾼다 — ı·ſ·ß처럼 대문자가 되며 모양이 바뀌는 글자도 예전과 같게 판정한다
        String text = token.toUpperCase(Locale.ROOT);
        int tickerEnd = Chars.skipWhile(text, 0, Chars::isAsciiUpper);
        if (tickerEnd < 1 || tickerEnd > MAX_TICKER || tickerEnd >= text.length()
                || SEPARATORS.indexOf(text.charAt(tickerEnd)) < 0) {
            return Optional.empty();
        }
        int classEnd = Chars.skipWhile(text, tickerEnd + 1, Chars::isAsciiUpper);
        int classLength = classEnd - tickerEnd - 1;
        boolean tailOk = classEnd == text.length()
                || (classEnd == text.length() - 1 && TRAILING.indexOf(text.charAt(classEnd)) >= 0);
        return classLength >= 1 && classLength <= MAX_CLASS && tailOk
                ? Optional.of(new ClassShare(text.substring(0, tickerEnd), text.substring(tickerEnd + 1, classEnd)))
                : Optional.empty();
    }

    /** 사용자·화면이 쓰는 점 표기({@code BRK.B}). */
    public String dotted() {
        return ticker + "." + klass;
    }

    /** KIS 해외 마스터의 표기({@code BRK/B}) → ADR-0001. */
    public String kis() {
        return ticker + "/" + klass;
    }
}
