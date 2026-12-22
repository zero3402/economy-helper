package io.saiden.economyhelper.telegram.adapter.out;

import io.saiden.economyhelper.shared.support.Chars;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 텔레그램 HTML을 상한에 맞춰 자른다 — 잘라도 거절당하지 않는 모양을 지킨다. */
final class HtmlTruncator {

    private static final Logger log = LoggerFactory.getLogger(HtmlTruncator.class);

    /** 닫아 줄 태그 — {@link #closeOpenTags}. 우리가 쓰는 텔레그램 HTML 태그뿐이다. */
    private static final Set<String> CLOSABLE_TAGS = Set.of("b", "i", "code", "pre", "a", "blockquote");

    private HtmlTruncator() {
    }

    /**
     * 상한을 넘기면 잘라 보낸다 — 전부 실패하는 것보다 일부라도 가는 게 낫다.
     *
     * <p><b>HTML 모드에서는 자르는 위치가 위험하다.</b> 태그 한가운데나 열린 태그 상태로
     * 끊기면 텔레그램이 "can't parse entities"로 <b>메시지 전체를 거절한다</b> —
     * 일부라도 보내려던 것이 도리어 전부를 잃는다.
     *
     * @param limit 메시지와 사진 설명의 상한이 다르다
     */
    static String truncate(String text, int limit) {
        if (text == null || text.length() <= limit) {
            return text;
        }
        log.warn("메시지가 {}자로 상한({})을 넘어 잘라 보냅니다", text.length(), limit);

        // ⚠️ 닫는 태그까지 예산에 넣는다 — 닫는 태그가 상한을 넘기면 400으로 통째로 거절된다.
        //    자를 위치에 따라 닫을 태그가 달라지므로, 넘치면 그만큼 더 줄여 다시 맞춘다.
        int budget = limit - 1;
        while (budget > 0) {
            // 생략 표시는 닫는 태그 앞에 넣는다 — 뒤에 붙이면 서식 밖으로 튀어나온다
            String candidate = closeOpenTags(cutAt(text, budget) + "…");
            if (candidate.length() <= limit) {
                return candidate;
            }
            budget -= Math.max(1, candidate.length() - limit);
        }
        return "…";
    }

    /**
     * 안전한 자리에서 자른다 — <b>태그·엔티티·서로게이트 쌍을 쪼개지 않는다.</b>
     *
     * <p>셋 다 쪼개지면 텔레그램이 {@code can't parse entities}로 메시지를 통째로 거절하거나
     * 깨진 문자가 나간다. 서로게이트가 실제로 걸리는 이유는 등락률 이모지(🔴/🔵)가
     * 보조 평면 문자이고 그게 긴 통 안에 들어 있기 때문이다.
     */
    private static String cutAt(String text, int budget) {
        int end = Math.min(budget, text.length());
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        String cut = text.substring(0, end);

        // 태그 한가운데서 끊겼으면 그 조각을 버린다
        int lastOpen = cut.lastIndexOf('<');
        if (lastOpen > cut.lastIndexOf('>')) {
            cut = cut.substring(0, lastOpen);
        }
        // 엔티티 한가운데서 끊겼으면(&am) 그 조각도 버린다 — '&'만 남는 것도 거절 사유다
        int lastAmp = cut.lastIndexOf('&');
        if (lastAmp > cut.lastIndexOf(';')) {
            cut = cut.substring(0, lastAmp);
        }
        return cut;
    }

    /** 열린 채 남은 태그를 닫는다. 여는 순서의 역순으로 닫아야 중첩이 맞는다. */
    private static String closeOpenTags(String html) {
        Deque<String> open = new ArrayDeque<>();
        for (int at = html.indexOf('<'); at >= 0; at = html.indexOf('<', at + 1)) {
            boolean closing = at + 1 < html.length() && html.charAt(at + 1) == '/';
            int nameStart = closing ? at + 2 : at + 1;
            int nameEnd = Chars.skipWhile(html, nameStart, HtmlTruncator::isWordChar);
            String name = html.substring(nameStart, nameEnd);
            if (!CLOSABLE_TAGS.contains(name) || html.indexOf('>', nameEnd) < 0) {
                continue;
            }
            if (!closing) {
                open.push(name);
            } else if (!open.isEmpty() && open.peek().equals(name)) {
                open.pop();
            }
        }
        StringBuilder closed = new StringBuilder(html);
        while (!open.isEmpty()) {
            closed.append("</").append(open.pop()).append(">");
        }
        return closed.toString();
    }

    /** 태그 이름 글자 — 이름이 여기서 끝나야 {@code <br>}이 {@code <b>}로 읽히지 않는다. */
    private static boolean isWordChar(int c) {
        return Chars.isAsciiLetter(c) || Chars.isAsciiDigit(c) || c == '_';
    }
}
