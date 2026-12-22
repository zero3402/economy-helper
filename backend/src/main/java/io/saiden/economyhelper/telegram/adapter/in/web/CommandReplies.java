package io.saiden.economyhelper.telegram.adapter.in.web;

import io.saiden.economyhelper.crypto.application.CryptoService;
import io.saiden.economyhelper.crypto.domain.CryptoQuote;
import io.saiden.economyhelper.fx.application.FxService;
import io.saiden.economyhelper.fx.domain.FxRate;
import io.saiden.economyhelper.news.application.NewsFacade;
import io.saiden.economyhelper.news.domain.NewsItem;
import io.saiden.economyhelper.shared.support.Concurrently;
import io.saiden.economyhelper.shared.support.Outage;
import io.saiden.economyhelper.stock.application.Answer;
import io.saiden.economyhelper.stock.application.StockService;
import io.saiden.economyhelper.stock.domain.StockOutlook;
import io.saiden.economyhelper.stock.domain.StockQuote;
import io.saiden.economyhelper.telegram.presentation.ChartImage;
import io.saiden.economyhelper.telegram.presentation.Charts;
import io.saiden.economyhelper.telegram.presentation.CryptoFormatter;
import io.saiden.economyhelper.telegram.presentation.FxFormatter;
import io.saiden.economyhelper.telegram.presentation.HelpFormatter;
import io.saiden.economyhelper.telegram.presentation.MessageLayout;
import io.saiden.economyhelper.telegram.presentation.NewsFormatter;
import io.saiden.economyhelper.telegram.presentation.StockFormatter;
import io.saiden.economyhelper.telegram.presentation.WeatherFormatter;
import io.saiden.economyhelper.weather.application.WeatherFacade;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 명령 하나의 답을 만든다 — 어디로·어떻게 보내는지는 {@link TelegramWebhookController}가 맡는다.
 */
@Component
public class CommandReplies {

    private static final Logger log = LoggerFactory.getLogger(CommandReplies.class);

    private final NewsFacade newsFacade;
    private final CryptoService cryptoService;
    private final FxService fxService;
    private final StockService stockService;
    private final WeatherFacade weatherFacade;

    public CommandReplies(NewsFacade newsFacade, CryptoService cryptoService, FxService fxService,
                          StockService stockService, WeatherFacade weatherFacade) {
        this.newsFacade = newsFacade;
        this.cryptoService = cryptoService;
        this.fxService = fxService;
        this.stockService = stockService;
        this.weatherFacade = weatherFacade;
    }

    /**
     * 명령 하나에 대한 답을 만든다.
     *
     * <p><b>출처 장애({@link Outage})는 여기서 한 번만 잡는다</b> — 종목·코인·뉴스가 각자의 {@code Unavailable}을
     * 던지지만 답은 하나(「잠시 후 다시」)다. 「못 찾음」으로 답하면 사용자가 다시 묻지 않는다(stock/AGENTS.md).
     * 예상한 실패라 마지막 그물(ERROR·스택)까지 올리지 않는다.
     */
    Reply to(ParsedCommand command) {
        try {
            return answer(command);
        } catch (Outage e) {
            log.warn("[webhook] {} 답 없음 — {}", command.command(), e.getMessage());
            return Reply.plain(MessageLayout.unavailable(command.command()));
        }
    }

    /**
     * {@code default} 없는 switch 식이라 <b>명령을 더하면 컴파일이 깨진다</b> —
     * 새 명령을 여기서 빠뜨려 조용히 무응답이 되는 일을 컴파일러가 막아 준다.
     */
    private Reply answer(ParsedCommand command) {
        return switch (command.command()) {
            case NEWS -> newsReply(command);
            case CRYPTO -> cryptoReply(command);
            case FX -> fxService.usdToKrw()
                    // 차트는 보충이다 — 일봉을 못 받아도 환율은 그대로 나간다
                    .map(rate -> Reply.plain(FxFormatter.format(rate), fxChart()))
                    .orElseGet(() -> Reply.plain(FxFormatter.unavailable()));
            case STOCK -> stockService.answer(command.argument())
                    .map(this::stockReply)
                    .orElseGet(() -> Reply.plain(StockFormatter.notFound(command.argument())));
            case WEATHER -> weatherReply(command.argument());
            case HELP -> Reply.plain(HelpFormatter.help());
        };
    }

    /**
     * 기사마다 통을 쪼개므로 미리보기를 켠다.
     *
     * <p>⚠️ 검색어가 없으면 브리핑과 같은 목록을 준다(이유는 {@code Command.NEWS}). 빈손 문구도 갈린다 —
     * 검색어가 없으면 못 찾은 대상이 없으므로 {@code formatAll}이 브리핑 문구를 준다.
     */
    private Reply newsReply(ParsedCommand command) {
        List<NewsItem> found = command.hasArgument()
                ? newsFacade.search(command.argument())
                : newsFacade.digest();
        return command.hasArgument() && found.isEmpty()
                ? Reply.plain(NewsFormatter.noResults(command.argument(), newsFacade.window()))
                : new Reply(NewsFormatter.formatAll(found), true, null);
    }

    /**
     * 시세와 환율을 <b>겹쳐</b> 묻는다 — 환율은 바이낸스 값의 원화 환산과 김프에만 쓰지만, 시세가
     * 끝난 뒤에 묻기 시작하면 그 왕복이 답 시간에 통째로 얹힌다.
     *
     * <p>대가: 못 찾은 코인·바이낸스 미상장 코인에도 환율을 한 번 묻는다. 환율은 1분 캐시라 같은 분의
     * 다음 질문은 공짜이고, {@code orNull}은 던지지 않아 겹친 쪽의 실패가 시세를 막지 않는다.
     * 쓰는 것은 바이낸스가 붙었을 때뿐이다 — 브리핑 코인 통과 같은 함수다.
     */
    private Reply cryptoReply(ParsedCommand command) {
        Concurrently.Pair<Optional<CryptoQuote>, FxRate> both =
                Concurrently.both(() -> cryptoService.quote(command.argument()), fxService::orNull);
        return both.first()
                .map(quote -> Reply.plain(CryptoFormatter.format(List.of(quote),
                        quote.binance().hasPrice() ? both.second() : null), cryptoChart(quote)))
                .orElseGet(() -> Reply.plain(CryptoFormatter.notFound(command.argument())));
    }

    /**
     * 미국 종목이면 원화도 함께 보여준다. 환율 조회가 실패하면 달러만 나간다 — 환산을 못 한다고
     * 시세 자체를 막을 이유가 없다. ⚠️ <b>미국 종목일 때만 환율을 묻는다</b>({@link #fxFor}).
     */
    private Reply stockReply(Answer answer) {
        // 전망이 없으면 빈 맵 — 그러면 그 줄이 아예 안 적힌다
        Map<StockQuote, StockOutlook> outlooks = answer.outlook() == null
                ? Map.of()
                : Map.of(answer.quote(), answer.outlook());
        return Reply.plain(StockFormatter.format(List.of(answer.quote()), fxFor(answer.quote()), outlooks),
                stockChart(answer));
    }

    /** 답이 일일 예보라 링크가 없다 — 미리보기를 켤 이유가 없다. */
    private Reply weatherReply(String query) {
        WeatherFacade.Lookup found = weatherFacade.search(query);
        return Reply.plain(switch (found.reason()) {
            case FOUND -> WeatherFormatter.format(found.places());
            // 지역을 안 적은 것과 적었는데 못 찾은 것은 사용자가 할 일이 다르다
            case NO_PLACE -> WeatherFormatter.needsPlace();
            case NOT_FOUND -> WeatherFormatter.notFound(query);
            case UNREADABLE_DATE -> WeatherFormatter.unreadableDate();
            case TOO_FAR_AHEAD -> WeatherFormatter.tooFarAhead(found.lastForecastDay());
            case UNAVAILABLE -> WeatherFormatter.unavailable();
        });
    }

    /** 코인 일봉 차트 — 상장 직후 코인은 칸이 모자라 그림이 없을 수 있다. */
    private Supplier<Optional<ChartImage>> cryptoChart(CryptoQuote quote) {
        if (quote.market() == null) {
            // 업비트에 없는 코인이다(바이낸스만 상장) — 일봉을 물을 곳이 없다
            return null;
        }
        return () -> Charts.of("webhook", quote.name(), "KRW", () -> cryptoService.dailyBars(quote.market()));
    }

    /**
     * 일봉 차트 — <b>국내 종목·국내 지수·미국 종목·미국 지수 전부.</b>
     *
     * <p>{@code Answer}가 일봉 열쇠({@code Series})를 들고 오므로 여기서 종류를 가리지 않는다.
     * <b>열쇠가 없는 답만 빠진다</b> — 색인에도 없어 공공데이터포털 이름 검색으로만 찾은 경우다.
     * 그때도 답은 그대로 나간다.
     */
    private Supplier<Optional<ChartImage>> stockChart(Answer answer) {
        if (answer.series() == null) {
            return null;
        }
        return () -> Charts.of("webhook", answer.quote().name(), answer.quote().currency().unit(),
                () -> stockService.dailyBarsOf(answer.series()));
    }

    /**
     * 이 시세에 환산이 필요한가 — <b>필요할 때만 환율을 묻는다.</b>
     *
     * <p>{@code Money.convertible()}이 곧 「원화 줄이 붙는가」다({@code this == USD}).
     * 국내 종목과 지수는 거짓이라 부르지 않는다 — 안 쓸 값에 KIS 호출과 간격을 쓰지 않는다.
     */
    private FxRate fxFor(StockQuote quote) {
        return quote.currency().convertible() ? fxService.orNull() : null;
    }

    private Supplier<Optional<ChartImage>> fxChart() {
        return () -> Charts.of("webhook", "환율", "KRW", fxService::dailyBars);
    }

    /**
     * 답 한 건.
     *
     * @param texts   보낼 본문들. 뉴스만 여럿이고 나머지는 한 통짜리 목록이다
     * @param preview 링크 미리보기를 띄울지. 링크가 있는 통(뉴스)만 참이다
     */
    record Reply(List<String> texts, boolean preview, Supplier<Optional<ChartImage>> chart) {

        static Reply plain(String text) {
            return new Reply(List.of(text), false, null);
        }

        /** @param chart <b>지연 평가</b>된다 — 글 발송과 겹쳐 불리고 사진은 글 다음에 나간다. 실패는 빈 값이고 글은 이미 갔다 */
        static Reply plain(String text, Supplier<Optional<ChartImage>> chart) {
            return new Reply(List.of(text), false, chart);
        }
    }
}
