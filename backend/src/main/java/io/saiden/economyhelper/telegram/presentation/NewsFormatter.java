package io.saiden.economyhelper.telegram.presentation;

import static io.saiden.economyhelper.telegram.presentation.MessageLayout.bold;
import static io.saiden.economyhelper.telegram.presentation.MessageLayout.dateTime;
import static io.saiden.economyhelper.telegram.presentation.MessageLayout.empty;
import static io.saiden.economyhelper.telegram.presentation.MessageLayout.head;
import static io.saiden.economyhelper.telegram.presentation.MessageLayout.title;

import io.saiden.economyhelper.news.domain.NewsCategory;
import io.saiden.economyhelper.news.domain.NewsItem;
import io.saiden.economyhelper.shared.support.Chars;
import io.saiden.economyhelper.telegram.adapter.in.web.Command;
import io.saiden.economyhelper.telegram.adapter.out.TelegramClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 뉴스 통 — <b>여러 기사를 한 통에 묶고, 상한을 넘을 때만 기사 경계에서 나눈다.</b>
 *
 * <p><b>검색과 브리핑이 같은 조립을 쓴다.</b> 다른 것은 제목과 묶는 단위뿐이다 —
 * 브리핑은 카테고리마다 한 통, 검색은 전부 한 통이다.
 *
 * <p>링크 미리보기는 끄고 보낸다({@code TelegramClient}). 텔레그램은 카드를 메시지 맨 아래에
 * 하나만 붙여서, 묶은 통에 켜면 첫 기사 카드가 마지막 기사 것처럼 보인다.
 */
public final class NewsFormatter {

    /** 왜 영문인지 밝히지 않으면 고장으로 보인다. */
    private static final String UNTRANSLATED = "\n\n<i>번역이 일시적으로 불가해 원문 그대로 보냅니다.</i>";

    private NewsFormatter() {
    }

    /** 브리핑과 검색어 없는 {@code /news} — 카테고리마다 묶는다. 기사가 없는 카테고리는 통이 없다. */
    public static List<String> digest(List<NewsItem> items) {
        if (items.isEmpty()) {
            return List.of(empty(Command.NEWS));
        }
        return Arrays.stream(NewsCategory.values())
                .flatMap(category -> pages(
                        bold(Command.NEWS.section() + " · " + nameOf(category)),
                        items.stream().filter(item -> item.category() == category).toList()).stream())
                .toList();
    }

    /** {@code /news 검색어} — 카테고리로 나누지 않는다. 빈손은 {@link #noResults}가 답한다. */
    public static List<String> search(List<NewsItem> items) {
        return pages(title(Command.NEWS), items);
    }

    private static String nameOf(NewsCategory category) {
        return switch (category) {
            case CRYPTO -> "코인";
            case ECONOMY -> "경제";
        };
    }

    /**
     * 받은 순서대로 담다가 상한을 넘기 직전에 새 통을 연다 — 번호는 이어진다.
     *
     * <p>⚠️ {@code HtmlTruncator}에 맡기면 안 된다. 상한은 태그와 링크 주소까지 세므로(AP 링크는 수백 자다)
     * 뒤쪽 기사가 소리 없이 사라진다. 기사 하나가 혼자 넘칠 때만 그쪽이 자른다.
     */
    private static List<String> pages(String title, List<NewsItem> items) {
        List<String> pages = new ArrayList<>();
        StringBuilder page = new StringBuilder(title);
        boolean untranslated = false;
        for (int i = 0; i < items.size(); i++) {
            NewsItem item = items.get(i);
            // 한 건뿐이면 번호가 알려 주는 것이 없다
            String block = "\n\n" + (items.size() == 1 ? "" : (i + 1) + ". ") + article(item);
            boolean hasArticle = page.length() > title.length();
            if (hasArticle && page.length() + block.length() + UNTRANSLATED.length() > TelegramClient.MAX_MESSAGE_LENGTH) {
                pages.add(page + (untranslated ? UNTRANSLATED : ""));
                page = new StringBuilder(title);
                untranslated = false;
            }
            page.append(block);
            untranslated |= !item.translated();
        }
        if (!items.isEmpty()) {
            pages.add(page + (untranslated ? UNTRANSLATED : ""));
        }
        return pages;
    }

    /**
     * 기사 한 건 — <b>굵은 제목(곧 링크) / 본문 인용 / 매체 · 발행 시각</b>.
     *
     * <p>{@code publishedAt}에 {@code null} 방어를 두지 않는다. {@code Article}이 생성 시점에
     * 강제하고({@code "publishedAt is required"}) {@code RssFeedClient}는 날짜 없는 항목을
     * 아예 버리므로, 여기까지 온 값에는 날짜가 반드시 있다.
     */
    private static String article(NewsItem item) {
        return "<a href=\"" + Html.escapeAttribute(item.link()) + "\">" + bold(item.title()) + "</a>\n"
                + (item.body().isBlank() ? "" : "<blockquote>" + Html.escape(item.body()) + "</blockquote>\n")
                + unlinkable(Html.escape(item.sourceName())) + " · " + dateTime(item.publishedAt());
    }

    /**
     * 텔레그램이 <b>스스로 링크로 만들지 못하게</b> 막는다.
     *
     * <p><b>왜 필요한가.</b> 출처 줄은 평문인데 {@code Example.com}처럼 표기에 TLD가 들어 있으면
     * 텔레그램이 그걸 주소로 알아보고 <b>매체 홈페이지로 가는 링크를 만든다.</b> 그러면 기사마다
     * 링크가 둘이 되고, 사용자가 기사인 줄 알고 누르면 홈페이지가 열린다. 피드가 준 것이 아니라
     * (RSS item에는 {@code <link>}가 하나뿐이다) 화면에서 생겨나는 링크다.
     *
     * <p><b>점 앞에 폭 없는 문자(U+2060 WORD JOINER)를 끼운다.</b> 눈에 보이지 않고 줄바꿈도
     * 일으키지 않아 <b>화면 모양이 그대로다</b> — 링크만 사라진다. {@code <code>}로 감싸는 방법도
     * 있지만 이 파일이 모노스페이스를 쓰지 않기로 했고(복사 버튼이 붙는다), {@code <a>}로 감싸면
     * "값과 설명은 평문"이라는 규칙이 깨진다.
     *
     * <p><b>매체 이름을 지목하지 않는다.</b> 표기에 TLD가 있으면 무엇이든 끊는다 —
     * {@code .com}이 든 매체가 늘어도 따라온다. 매체 쪽({@code NewsSource.displayName})은
     * 손대지 않는다: REST 응답과 로그에는 깨끗한 이름이 나가야 한다.
     */
    private static String unlinkable(String escaped) {
        StringBuilder out = new StringBuilder(escaped.length());
        for (int i = 0; i < escaped.length(); i++) {
            char c = escaped.charAt(i);
            if (c == '.' && startsTld(escaped, i + 1)) {
                out.append(WORD_JOINER);
            }
            out.append(c);
        }
        return out.toString();
    }

    private static final char WORD_JOINER = '\u2060';

    /**
     * 점 뒤가 TLD 꼬리인가 — {@code Example.com}의 {@code com}. 영문자가 둘 이상 이어지고 그 뒤가
     * 낱말 글자(영문·숫자·{@code _})가 아닐 때만이다. 문장 끝 마침표나 소수점은 걸리지 않는다.
     */
    private static boolean startsTld(String text, int from) {
        int end = Chars.skipWhile(text, from, Chars::isAsciiLetter);
        if (end - from < 2) {
            return false;
        }
        return end == text.length() || !(Chars.isAsciiDigit(text.charAt(end)) || text.charAt(end) == '_');
    }

    /**
     * <b>왜 없는지 함께 말한다.</b> "찾지 못했습니다"만 있으면 사용자는 봇 고장으로 읽는다 —
     * 실제로는 그 주제 기사가 창 안에 없었을 뿐이다. 창을 인자로 받는 이유는 설정을 바꿨을 때
     * 문구가 따라오지 않으면 그 자체로 거짓말이 되기 때문이다.
     */
    public static String noResults(String query, Duration window) {
        return head(Command.NEWS)
                + "'" + Html.escape(query) + "'에 해당하는 최근 " + window.toHours() + "시간 뉴스를 찾지 못했습니다.";
    }
}
