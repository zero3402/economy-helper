package io.saiden.economyhelper.news.adapter.out.feed;

import com.rometools.rome.feed.synd.SyndContent;
import com.rometools.rome.feed.synd.SyndEntry;
import com.rometools.rome.feed.synd.SyndFeed;
import com.rometools.rome.io.SyndFeedInput;
import io.saiden.economyhelper.news.domain.Article;
import io.saiden.economyhelper.news.domain.FeedType;
import io.saiden.economyhelper.news.domain.NewsSource;
import io.saiden.economyhelper.shared.support.Chars;
import java.io.StringReader;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

/**
 * 표준 RSS 2.0 파서 — AP(구글 뉴스 프록시)를 뺀 매체 전부.
 *
 * <p>Rome이 매체별 스키마 차이는 흡수하지만 <b>규격 위반까지 흡수하지는 않는다.</b>
 * 값은 CDATA 주변 공백·태그·엔티티를 걷어내야 한다({@link #clean}). 날짜가 RFC 822를 어긴 항목은
 * Rome이 날짜를 못 읽어 그 항목만 빠진다 — 시각을 추정해 채우지 않는다(그런 매체는 2026-11-24에 뺐다).
 */
@Component
public class RssFeedClient implements FeedClient {

    private static final Logger log = LoggerFactory.getLogger(RssFeedClient.class);

    /** 요약 끝에 붙는 상투구 — Guardian이 전 항목에 단다(2026-12-08 실측 40/40). */
    private static final String READ_MORE = "Continue reading...";

    @Override
    public FeedType type() {
        return FeedType.RSS;
    }

    @Override
    public List<Article> parse(NewsSource source, String xml) {
        SyndFeed feed;
        try {
            SyndFeedInput input = new SyndFeedInput();
            // 외부 엔티티 주입 차단. Rome 기본값이지만 피드는 외부 입력이라 명시한다.
            input.setAllowDoctypes(false);
            feed = input.build(new StringReader(xml));
        } catch (Exception e) {
            throw new FeedParseException(source, "피드 XML을 파싱할 수 없습니다", e);
        }

        List<SyndEntry> entries = feed.getEntries();
        List<Article> articles = new ArrayList<>(entries.size());
        for (SyndEntry entry : entries) {
            // rank는 살아남은 개수 기준이다 — 건너뛴 항목이 순위에 구멍을 내지 않는다.
            Article article = toArticle(source, entry, articles.size());
            if (article != null) {
                articles.add(article);
            }
        }
        // ⚠️ 항목은 있는데 하나도 못 읽었으면 빈 목록이 아니라 실패다 — 매체가 날짜 모양을 바꾸면 전 항목이 빠지는데,
        //    빈 목록은 「그 매체 오늘 기사 없음」으로 읽혀 소리 없이 사라지고 다 그러면 「찾지 못했습니다」가 나간다
        if (!entries.isEmpty() && articles.isEmpty()) {
            throw new FeedParseException(source, "항목 " + entries.size() + "건을 하나도 읽지 못했습니다(날짜·제목·링크)", null);
        }
        return List.copyOf(articles);
    }

    /** 필수 필드가 빠진 항목은 건너뛴다. 한 건의 결함으로 피드 전체를 잃지 않기 위해서다. */
    private Article toArticle(NewsSource source, SyndEntry entry, int rank) {
        String title = normalizeTitle(clean(entry.getTitle()));
        String link = entry.getLink() == null ? null : entry.getLink().trim();
        Instant publishedAt = entry.getPublishedDate() == null
                ? null
                : entry.getPublishedDate().toInstant();

        if (title.isBlank() || link == null || link.isBlank() || publishedAt == null) {
            log.warn("[{}] 필수 필드가 없어 항목을 건너뜁니다 (title={}, link={}, pubDate={})",
                    source, !title.isBlank(), link != null && !link.isBlank(), publishedAt != null);
            return null;
        }
        if (syndicatedFromPaywall(entry.getAuthor())) {
            log.debug("[{}] 페이월 매체의 재게재본이라 건너뜁니다 (author={})", source, entry.getAuthor());
            return null;
        }
        return new Article(source, title, extractDescription(entry), link, publishedAt, rank);
    }

    /**
     * 이 항목이 <b>페이월 매체의 기사를 얹어 놓은 것</b>인가.
     *
     * <p><b>호스트 필터만으로는 못 막는다.</b> {@link NewsSource#owns}는 링크가 그 매체를 떠났는지를
     * 보는데, 매체가 Reuters·Bloomberg 기사를 <b>자기 도메인에 얹어</b> 내면 허용 목록을 그대로
     * 통과한다(옛 매체 Investing.com의 2026-08-17 실측 피드 첫 항목이 {@code <author>Reuters</author>}였다). 그런 재게재본은 가입 벽이 붙는 일이 있어
     * "링크를 눌러도 못 읽는 기사는 답이 아니다"라는 이 프로젝트의 기준에 걸린다.
     *
     * <p>그래서 두 겹이다 — <b>밖으로 나가는 링크는 호스트가, 안에 얹힌 남의 기사는 여기가</b> 막는다.
     *
     * <p>목록이 짧은 이유는 {@link NewsSource}의 주석과 같다 — <b>우리가 고른 피드에 실제로
     * 실려 오는 것</b>만 적는다.
     *
     * <p>author가 비어 있으면 거짓이다 — AP 프록시 피드가 그렇다. 호스트 필터가 이미 받치고 있어
     * 모르는 것을 버리는 쪽으로 기울일 이유가 없다.
     */
    private static boolean syndicatedFromPaywall(String author) {
        if (author == null || author.isBlank()) {
            return false;
        }
        String normalized = author.toLowerCase(Locale.ROOT);
        return PAYWALL_AUTHORS.stream().anyMatch(normalized::contains);
    }

    /** 전부 소문자로 둘 것 — 비교가 소문자로 이뤄진다. */
    private static final List<String> PAYWALL_AUTHORS = List.of(
            "reuters", "bloomberg", "dow jones", "wall street journal", "wsj",
            "barron", "financial times", "the economist");

    /** Google News처럼 제목에 매체명 꼬리가 붙는 피드가 재정의한다. */
    protected String normalizeTitle(String title) {
        return title;
    }

    /** 요약문을 쓸 수 없는 피드가 재정의해 {@code null}을 돌려준다. */
    protected String extractDescription(SyndEntry entry) {
        SyndContent description = entry.getDescription();
        if (description == null) {
            return null;
        }
        String value = clean(description.getValue());
        if (value.endsWith(READ_MORE)) {
            value = value.substring(0, value.length() - READ_MORE.length()).strip();
        }
        return value.isBlank() ? null : value;
    }

    /** CDATA 주변 공백, HTML 태그, 연속 공백을 걷어낸다. */
    protected static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        // 피드가 HTML을 이스케이프해 넣으면(&lt;p&gt;·S&amp;P) Rome이 한 겹만 벗긴 채 준다 — 풀어야 화면이 「S&amp;amp;P」를
        // 찍지 않는다. 푼 뒤에 태그를 걷되 <b>태그 모양일 때만</b> 걷는다({@link #stripTags}) — 본문의 「&lt; 5%」가 풀려
        // 「<」가 되면 다음 「>」까지 먹혔다
        return Chars.collapseSpaces(stripTags(decodeEntities(raw)));
    }

    /**
     * HTML 태그를 공백으로 바꾼다. 태그는 {@code <} 바로 뒤가 영문자·{@code /}·{@code !}이고 {@code >}로 닫힌 것이다
     * (HTML 규격의 태그 열기와 같다) — {@code a < b}·{@code <5%}의 {@code <}는 글자로 둔다.
     */
    static String stripTags(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            int close = c == '<' && opensTag(text, i + 1) ? text.indexOf('>', i + 1) : -1;
            if (close < 0) {
                out.append(c);
                i++;
            } else {
                out.append(' ');
                i = close + 1;
            }
        }
        return out.toString();
    }

    private static boolean opensTag(String text, int at) {
        if (at >= text.length()) {
            return false;
        }
        char next = text.charAt(at);
        return Chars.isAsciiLetter(next) || next == '/' || next == '!';
    }

    /**
     * 이름·숫자 엔티티를 푼다({@link HtmlUtils} — HTML 4 이름 전부, 거기 없는 XML의 {@code &apos;}도).
     * 모르는 것은 그대로 둔다 — 지어 넣지 않는다. {@code &nbsp;}는 보통 공백이 된다.
     */
    static String decodeEntities(String text) {
        return HtmlUtils.htmlUnescape(text.replace("&apos;", "'")).replace('\u00A0', ' ');
    }
}
