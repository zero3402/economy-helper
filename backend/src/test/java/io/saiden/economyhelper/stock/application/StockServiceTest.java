package io.saiden.economyhelper.stock.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.saiden.economyhelper.config.EconomyHelperProperties.Index;
import io.saiden.economyhelper.config.EconomyHelperProperties.UsSymbol;
import io.saiden.economyhelper.shared.domain.Price;
import io.saiden.economyhelper.stock.adapter.out.datago.DataGoStockClient;
import io.saiden.economyhelper.stock.adapter.out.datago.EtfPriceApi;
import io.saiden.economyhelper.stock.adapter.out.datago.StockPriceApi;
import io.saiden.economyhelper.stock.adapter.out.datago.StockPriceApi.StockPrice;
import io.saiden.economyhelper.stock.adapter.out.llm.StockResolver;
import io.saiden.economyhelper.stock.application.port.out.DomesticStockClient;
import io.saiden.economyhelper.stock.application.port.out.StockClient;
import io.saiden.economyhelper.stock.application.port.out.UsStockClient;
import io.saiden.economyhelper.stock.domain.Listing;
import io.saiden.economyhelper.stock.domain.ResolvedStock;
import io.saiden.economyhelper.stock.domain.StockOutlook;
import io.saiden.economyhelper.stock.domain.StockQuote;
import io.saiden.economyhelper.stock.domain.StockSource;
import io.saiden.economyhelper.testsupport.ServiceStubs;
import io.saiden.economyhelper.testsupport.TestGemini;
import io.saiden.economyhelper.testsupport.TestProperties;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

/**
 * 이 클래스가 책임지는 것은 <b>어디로 보내고, 죽으면 어디로 넘기느냐</b> 둘뿐이다.
 *
 * <p>값을 어떻게 읽는지는 출처가 안다({@code KisStockApiTest}·{@code DataGoStockClientTest}·
 * {@code FmpApiTest}). 동명 후보를 시가총액으로 가르는 규칙도 공공데이터포털 쪽으로 옮겨 갔다 —
 * 그 응답 모양을 아는 곳이 거기뿐이어야 하기 때문이다.
 *
 * <p>가장 중요한 주장은 <b>1순위가 성공하면 2순위를 부르지 않는다</b>는 것이다. 그게 무너지면
 * 이중화가 아니라 "매번 둘 다 부르기"가 되고, FMP 하루 250회가 헛되이 탄다.
 */
class StockServiceTest {

    private static final Index KOSPI = new Index("코스피", "0001");
    private static final Instant AT = Instant.parse("2026-08-18T08:00:00Z");

    private static StockQuote krStock(String name, String price, StockSource source) {
        return new StockQuote(name, new Price(new BigDecimal(price)), null, StockQuote.Money.KRW,
                StockQuote.Market.DOMESTIC, source, AT, source == StockSource.KIS);
    }

    private static StockQuote usQuote(String name, StockSource source) {
        return new StockQuote(name, new Price(new BigDecimal("306.19")), null, StockQuote.Money.USD,
                StockQuote.Market.US, source, AT, true);
    }

    // --- 이중화 ---

    @Test
    @DisplayName("국내는 한국투자증권이 1순위다 — 실시간을 주는 유일한 출처다")
    void prefersKisForDomestic() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of("005930", krStock("삼성전자", "268500", StockSource.KIS)));
        FakeDomestic dataGo = domestic(StockSource.DATA_GO, Map.of("005930", krStock("삼성전자", "274500", StockSource.DATA_GO)));

        // 목록을 일부러 거꾸로 넘긴다 — 순서는 주입 순서가 아니라 서비스가 정한다
        StockQuote quote = service(List.of(dataGo, kis), List.of(), noResolver())
                .answer("005930").map(Answer::quote).orElseThrow();

        assertThat(quote.source()).isEqualTo(StockSource.KIS);
        assertThat(quote.realtime()).isTrue();
        assertThat(dataGo.asked).as("1순위가 성공했으므로 2순위는 호출조차 되지 않는다").isEmpty();
    }

    @Test
    @DisplayName("1순위가 죽으면 2순위가 답한다 — 값의 성격은 전일 종가로 내려앉는다")
    void fallsBackToDataGo() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of());   // 걸리는 것이 없으면 던진다
        FakeDomestic dataGo = domestic(StockSource.DATA_GO, Map.of("005930", krStock("삼성전자", "274500", StockSource.DATA_GO)));

        StockQuote quote = service(List.of(kis, dataGo), List.of(), noResolver())
                .answer("005930").map(Answer::quote).orElseThrow();

        assertThat(quote.source()).isEqualTo(StockSource.DATA_GO);
        assertThat(quote.realtime())
                .as("폴백이 일어난 사실이 화면의 기준 줄에 '(종가)'로 드러난다")
                .isFalse();
        assertThat(kis.asked).as("1순위를 건너뛰지는 않는다").containsExactly("005930");
    }

    @Test
    @DisplayName("미국도 한국투자증권이 1순위이고 FMP가 받친다")
    void prefersKisForUs() {
        FakeUs kis = us(StockSource.KIS, Map.of());
        FakeUs fmp = us(StockSource.FMP, Map.of("AAPL", usQuote("애플", StockSource.FMP)));

        StockQuote quote = service(List.of(), List.of(fmp, kis),
                resolver(new ResolvedStock("US", "STOCK", "AAPL", "애플")))
                .answer("애플").map(Answer::quote).orElseThrow();

        assertThat(kis.asked).as("1순위를 먼저 부른다").containsExactly("AAPL");
        assertThat(quote.source()).isEqualTo(StockSource.FMP);
    }

    @Test
    @DisplayName("모든 출처가 장애면 「못 찾음」이 아니라 장애로 알린다 — 웹훅이 「잠시 후 다시」로 답한다")
    void signalsAnOutageWhenEverySourceIsDown() {
        // 200은 웹훅이 먼저 준다(TelegramWebhookControllerTest). 여기서 빈손을 주면 「찾지 못했습니다」가 나가
        // 사용자가 다시 묻지 않는다 — stock/AGENTS.md「출처가 전부 실패하면 … 잠시 후 다시」
        StockService service = service(List.of(down(StockSource.KIS), down(StockSource.DATA_GO)),
                List.of(), noResolver());

        assertThatThrownBy(() -> service.answer("005930")).isInstanceOf(Unavailable.class);
    }

    @Test
    @DisplayName("종목 색인과 이름 검색이 다 죽었으면 이름으로 물어도 「못 찾음」이 아니라 장애다")
    void signalsAnOutageWhenNameLookupsAreDown() {
        RecordingNames deadNames = new RecordingNames(Map.of()) {
            @Override
            public Optional<StockQuote> byName(String name) {
                throw new IllegalStateException("공공데이터포털 503");
            }
        };
        StockListings deadIndex = ServiceStubs.listingsOf(() -> {
            throw new IllegalStateException("종목 마스터 다운로드 실패");
        });
        StockService service = service(List.of(domestic(StockSource.KIS, Map.of())), List.of(), noResolver(),
                deadNames, deadIndex);

        assertThatThrownBy(() -> service.answer("삼성전자")).isInstanceOf(Unavailable.class);
    }

    @Test
    @DisplayName("공공데이터포털의 주식·ETF API가 다 죽었으면 이름으로 물어도 「못 찾음」이 아니라 장애다")
    void signalsAnOutageWhenBothNameSearchApisAreDown() {
        // ⚠️ 가짜가 아니라 진짜 DataGoStockClient다 — 두 API의 실패를 빈손으로 삼켜 Unavailable이
        //    영영 안 나던 것이 버그다. 위의 deadNames처럼 던지는 가짜로는 이 자리가 보이지 않는다
        DataGoStockClient names = new DataGoStockClient(deadStockApi(), null, deadEtfApi());
        StockService service = service(List.of(domestic(StockSource.KIS, Map.of())), List.of(), noResolver(),
                names, listings(SAMSUNG));

        assertThatThrownBy(() -> service.answer("없는이름")).isInstanceOf(Unavailable.class);
    }

    @Test
    @DisplayName("색인이 죽어도 이름 검색이 찾으면 그 답을 낸다 — 장애는 다른 길을 다 해 본 뒤에야 알린다")
    void answersByNameWhileTheIndexIsDown() {
        RecordingNames names = new RecordingNames(Map.of("삼성전자", krStock("삼성전자", "268500", StockSource.DATA_GO)));
        StockListings deadIndex = ServiceStubs.listingsOf(() -> {
            throw new IllegalStateException("종목 마스터 다운로드 실패");
        });
        StockService service = service(List.of(), List.of(), noResolver(), names, deadIndex);

        assertThat(service.answer("삼성전자")).isPresent();
    }

    @Test
    @DisplayName("브리핑 경로는 장애에도 던지지 않는다 — 종목마다 따로 실패하고 그 줄만 빠진다")
    void briefingPathsDropTheLineOnAnOutage() {
        StockService service = service(List.of(down(StockSource.KIS), down(StockSource.DATA_GO)),
                List.of(downUs(StockSource.KIS)), noResolver());

        assertThat(service.answersOf(List.of("005930"))).isEmpty();
        assertThat(service.indicesOf(List.of(KOSPI))).isEmpty();
        assertThat(service.usAnswersOf(List.of(new UsSymbol("AAPL", "애플")))).isEmpty();
    }

    @Test
    @DisplayName("한 출처라도 장애였으면 「못 찾음」이라 단정하지 않는다 — 그 출처는 알았을 수 있다")
    void anOutageOnOneSourceIsStillAnOutage() {
        StockService service = service(List.of(down(StockSource.KIS), domestic(StockSource.DATA_GO, Map.of())),
                List.of(), noResolver());

        assertThatThrownBy(() -> service.answer("005930")).isInstanceOf(Unavailable.class);
    }

    @Test
    @DisplayName("미국도 같다 — 출처가 전부 장애면 장애로 알린다")
    void signalsAnOutageForUsToo() {
        StockService service = service(List.of(), List.of(downUs(StockSource.KIS), downUs(StockSource.FMP)),
                resolver(new ResolvedStock("US", "STOCK", "AAPL", "애플")));

        assertThatThrownBy(() -> service.answer("애플")).isInstanceOf(Unavailable.class);
    }

    @Test
    @DisplayName("한 길이 장애여도 다른 길로 찾으면 답한다 — 장애는 전부 빈손일 때만 알린다")
    void triesTheOtherPathsBeforeReportingAnOutage() {
        RecordingNames names = new RecordingNames(Map.of("삼성전자",
                krStock("삼성전자", "274500", StockSource.DATA_GO)));
        StockService service = service(List.of(down(StockSource.KIS), down(StockSource.DATA_GO)), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", "005930", "삼성전자")), names);

        assertThat(service.answer("삼전")).get()
                .extracting(answer -> answer.quote().source()).isEqualTo(StockSource.DATA_GO);
    }

    // --- 라우팅 ---

    @Test
    @DisplayName("6자리 종목코드는 LLM을 건너뛴다 — 해석할 것이 없는데 Gemini를 태울 이유가 없다")
    void skipsLlmForPlainStockCode() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of("005930", krStock("삼성전자", "268500", StockSource.KIS)));
        StockService service = service(List.of(kis), List.of(), explodingResolver());

        // 군더더기가 붙은 형태도 같은 길로 간다 — QueryNormalizer가 '주가'를 떼어 준다
        for (String query : List.of("005930", "005930 주가", " 005930 ")) {
            assertThat(service.answer(query).map(Answer::quote)).as("입력 '%s'", query)
                    .get().extracting(StockQuote::name).isEqualTo("삼성전자");
        }
    }

    @Test
    @DisplayName("없는 종목코드는 이름 검색으로 넘기지 않는다 — 6자리 숫자는 이름일 수 없다")
    void returnsEmptyForUnknownStockCode() {
        RecordingNames names = new RecordingNames(Map.of());
        StockService service = service(List.of(domestic(StockSource.KIS, Map.of())),
                List.of(), explodingResolver(), names);

        assertThat(service.answer("999999").map(Answer::quote)).isEmpty();
        assertThat(names.asked).isEmpty();
    }

    @Test
    @DisplayName("LLM이 준 종목코드로 먼저 조회한다 — 이름 검색을 태우지 않는다")
    void usesCodeFromLlmFirst() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of("005930", krStock("삼성전자", "268500", StockSource.KIS)));
        RecordingNames names = new RecordingNames(Map.of());

        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", "005930", "삼성전자")), names);

        assertThat(service.answer("삼전").map(Answer::quote).orElseThrow().name()).isEqualTo("삼성전자");
        assertThat(kis.asked).containsExactly("005930");
        assertThat(names.asked).as("코드가 걸리면 이름 검색은 하지 않는다").isEmpty();
    }

    @Test
    @DisplayName("LLM이 없는 종목코드를 지어내면 이름으로 되돌아간다 — 환각을 그대로 믿지 않는다")
    void fallsBackToNameWhenLlmCodeIsBogus() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of());
        RecordingNames names = new RecordingNames(Map.of("삼성전자", krStock("삼성전자", "268500", StockSource.DATA_GO)));

        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", "999999", "삼성전자")), names);

        assertThat(service.answer("삼전").map(Answer::quote).orElseThrow().name()).isEqualTo("삼성전자");
        assertThat(kis.asked).as("지어낸 코드로 한 번은 조회해 본다").containsExactly("999999");
        assertThat(names.asked).as("비었으므로 이름으로 되돌아간다").contains("삼성전자");
    }

    @Test
    @DisplayName("LLM이 죽어도 원문으로 찾는다 — Gemini 장애가 /stock 전면 중단이 되면 안 된다")
    void fallsBackToRawQueryWhenLlmFails() {
        RecordingNames names = new RecordingNames(Map.of("삼성전자", krStock("삼성전자", "268500", StockSource.DATA_GO)));
        StockService service = service(List.of(), List.of(), noResolver(), names);

        assertThat(service.answer("삼성전자").map(Answer::quote).orElseThrow().name()).isEqualTo("삼성전자");
        assertThat(names.asked).contains("삼성전자");
    }

    @Test
    @DisplayName("걸리는 종목이 없으면 빈 결과 — 아무거나 돌려주면 오해한다")
    void returnsEmptyWhenNothingMatches() {
        StockService service = service(List.of(), List.of(), noResolver());

        assertThat(service.answer("없는종목zzz").map(Answer::quote)).isEmpty();
        assertThat(service.answer("").map(Answer::quote)).isEmpty();
        assertThat(service.answer(null).map(Answer::quote)).isEmpty();
    }

    @Test
    @DisplayName("지수는 종목이 아니라 지수 조회로 간다 — 종목코드도 통화 단위도 없다")
    void routesIndexToIndexLookup() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of(),
                Map.of("코스피", new StockQuote("코스피", new Price(new BigDecimal("6869.83")), null,
                        StockQuote.Money.NONE, StockQuote.Market.DOMESTIC, StockSource.KIS, AT, true)));
        RecordingNames names = new RecordingNames(Map.of());

        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "INDEX", null, "코스피")), names);

        StockQuote match = service.answer("코스피").map(Answer::quote).orElseThrow();

        assertThat(match.name()).isEqualTo("코스피");
        assertThat(match.currency())
                .as("통화가 없는 것이 곧 지수라는 뜻이다")
                .isEqualTo(StockQuote.Money.NONE);
        assertThat(kis.askedIndex)
                .as("업종코드는 비워 보낸다 — LLM에게 지수코드를 지어내게 두지 않는다")
                .containsExactly(new Index("코스피", null));
        assertThat(names.asked).as("지수는 종목 검색을 태우지 않는다").isEmpty();
    }

    @Test
    @DisplayName("지수를 못 찾으면 빈 결과 — 종목으로 되돌아가지 않는다")
    void returnsEmptyWhenIndexNotFound() {
        RecordingNames names = new RecordingNames(Map.of());
        StockService service = service(List.of(domestic(StockSource.KIS, Map.of())), List.of(),
                resolver(new ResolvedStock("KR", "INDEX", null, "없는지수")), names);

        assertThat(service.answer("없는지수").map(Answer::quote)).isEmpty();
        assertThat(names.asked).isEmpty();
    }

    @Test
    @DisplayName("미국은 국내 출처를 태우지 않는다 — 공공데이터포털에 애플이 있을 리 없다")
    void neverAsksDomesticSourcesForUs() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of());
        RecordingNames names = new RecordingNames(Map.of());
        FakeUs fmp = us(StockSource.FMP, Map.of("AAPL", usQuote("애플", StockSource.FMP)));

        StockService service = service(List.of(kis), List.of(fmp),
                resolver(new ResolvedStock("US", "STOCK", "AAPL", "애플")), names);

        assertThat(service.answer("애플").map(Answer::quote).orElseThrow().name()).isEqualTo("애플");
        assertThat(kis.asked).isEmpty();
        assertThat(names.asked).isEmpty();
    }

    @Test
    @DisplayName("미국인데 티커가 없으면 포기한다 — 이름으로 되짚을 경로가 없다")
    void givesUpWhenUsTickerMissing() {
        FakeUs fmp = us(StockSource.FMP, Map.of());
        StockService service = service(List.of(), List.of(fmp),
                resolver(new ResolvedStock("US", "STOCK", null, "무언가")));

        assertThat(service.answer("무언가").map(Answer::quote)).isEmpty();
        assertThat(fmp.asked).as("물어볼 심볼이 없는데 호출을 태울 이유가 없다").isEmpty();
    }

    @Test
    @DisplayName("LLM이 빈손이어도 원문이 티커 모양이면 미국으로 한 번 더 묻는다")
    void fallsBackToTheRawTickerWhenTheLlmIsBlank() {
        // 없으면 Gemini가 죽거나 거절할 때 사용자가 티커를 정확히 쳤는데도 빈손이다
        FakeUs kis = us(StockSource.KIS, Map.of("SCHD", usQuote("SCHD", StockSource.KIS)));
        RecordingNames names = new RecordingNames(Map.of());

        StockService service = service(List.of(), List.of(kis), noResolver(), names);

        assertThat(service.answer("schd").map(Answer::quote).orElseThrow().name()).isEqualTo("SCHD");
        assertThat(kis.askedSymbols)
                .as("소문자로 쳐도 대문자로 올려 묻는다 — QueryNormalizer가 소문자로 내린다")
                .containsExactly(new UsSymbol("SCHD", "SCHD"));
        assertThat(names.asked)
                .as("국내 이름 검색이 먼저다 — 티커 시도는 그게 다 빈손일 때의 마지막이다")
                .isNotEmpty();
    }

    @Test
    @DisplayName("⚠️ 군더더기가 붙어도 티커 폴백이 산다 — 원문을 그대로 보면 꺼진다")
    void findsTheTickerThroughNoiseWords() {
        // query.strip()에 정규식을 걸면 「JEPI 주가」·「JEPI?」에서 폴백이 꺼진다 — directCode처럼 forLookup을 쓴다
        FakeUs kis = us(StockSource.KIS, Map.of("JEPI", usQuote("JEPI", StockSource.KIS)));

        StockService service = service(List.of(), List.of(kis), noResolver(),
                new RecordingNames(Map.of()));

        assertThat(service.answer("JEPI 주가").map(Answer::quote).orElseThrow().name()).isEqualTo("JEPI");
        assertThat(kis.askedSymbols).containsExactly(new UsSymbol("JEPI", "JEPI"));
    }

    @Test
    @DisplayName("클래스 주식 티커(BRK.B)는 점을 지켜 묻는다 — 정규화가 점을 지우면 BRKB라는 없는 티커가 된다")
    void keepsTheClassShareSeparator() {
        FakeUs kis = us(StockSource.KIS, Map.of("BRK.B", usQuote("BRK.B", StockSource.KIS)));

        StockService service = service(List.of(), List.of(kis), noResolver(),
                new RecordingNames(Map.of()));

        assertThat(service.answer("brk.b 주가").map(Answer::quote).orElseThrow().name()).isEqualTo("BRK.B");
        assertThat(kis.askedSymbols).containsExactly(new UsSymbol("BRK.B", "BRK.B"));
    }

    @Test
    @DisplayName("줄바꿈·탭으로 띄어 쓴 클래스 주식도 찾는다 — 문자열의 \"\\s+\"는 공백 하나뿐이라 놓쳤다")
    void findsAClassShareSeparatedByANewline() {
        assertThat(StockService.classShare("brk.b\n주가")).contains("BRK.B");
        assertThat(StockService.classShare("주가\tbf-b")).contains("BF.B");
    }

    @Test
    @DisplayName("해석기가 「BRK-B」로 준 것과 친 「brk.b」는 같은 종목이다 — 방금 실패한 것을 다시 훑지 않는다")
    void treatsClassShareSpellingsAsTheSameTicker() {
        FakeUs kis = us(StockSource.KIS, Map.of());
        StockService service = service(List.of(), List.of(kis),
                resolver(new ResolvedStock("US", "STOCK", "BRK-B", "버크셔")), new RecordingNames(Map.of()));

        assertThat(service.answer("brk.b").map(Answer::quote)).isEmpty();
        assertThat(kis.askedSymbols).hasSize(1);
    }

    @Test
    @DisplayName("⚠️ 해석기가 이미 준 티커를 다시 묻지 않는다 — 거래소 셋을 두 번 훑는다")
    void neverRepeatsTheSameTickerLookup() {
        // KIS는 심볼당 거래소 셋을 1초 간격으로 훑는다. 같은 심볼을 두 번 물으면 3초가
        // 6초가 되고, 방금 실패한 조회라 결과도 같다
        FakeUs kis = us(StockSource.KIS, Map.of());

        StockService service = service(List.of(), List.of(kis),
                resolver(new ResolvedStock("US", "STOCK", "JEPI", "제피")));

        assertThat(service.answer("JEPI").map(Answer::quote)).isEmpty();
        assertThat(kis.askedSymbols).as("한 번만 물어야 한다").hasSize(1);
    }

    @Test
    @DisplayName("영문 장문 이름은 티커로 적는다 — 국내는 한글인데 미국만 영문이면 표기가 갈린다")
    void showsTheTickerInsteadOfALongEnglishName() {
        FakeUs kis = us(StockSource.KIS, Map.of("JEPI", usQuote("무엇이든", StockSource.KIS)));

        service(List.of(), List.of(kis), resolver(new ResolvedStock("US", "STOCK", "JEPI",
                "JPMorgan Equity Premium Income ETF"))).answer("JEPI").map(Answer::quote);

        assertThat(kis.askedSymbols).containsExactly(new UsSymbol("JEPI", "JEPI"));
    }

    @Test
    @DisplayName("한글 이름은 그대로 쓴다 — '애플'을 물었는데 'Apple Inc.'가 오면 안 된다")
    void keepsAKoreanName() {
        FakeUs kis = us(StockSource.KIS, Map.of("AAPL", usQuote("애플", StockSource.KIS)));

        service(List.of(), List.of(kis),
                resolver(new ResolvedStock("US", "STOCK", "AAPL", "애플"))).answer("애플").map(Answer::quote);

        assertThat(kis.askedSymbols).containsExactly(new UsSymbol("AAPL", "애플"));
    }

    @Test
    @DisplayName("LLM이 미국이라면서 티커를 안 줘도 원문으로 한 번 더 묻는다")
    void fallsBackToTheRawTickerWhenTheLlmGaveNoCode() {
        FakeUs kis = us(StockSource.KIS, Map.of("JEPI", usQuote("JEPI", StockSource.KIS)));

        StockService service = service(List.of(), List.of(kis),
                resolver(new ResolvedStock("US", "STOCK", null, "제이이피아이")));

        assertThat(service.answer("JEPI").map(Answer::quote).orElseThrow().name()).isEqualTo("JEPI");
        assertThat(kis.askedSymbols).containsExactly(new UsSymbol("JEPI", "JEPI"));
    }

    @Test
    @DisplayName("검색은 LLM이 준 한국어 이름을 실어 보낸다 — 미국만 영문이면 화면 표기가 갈린다")
    void carriesTheKoreanNameIntoTheUsLookup() {
        FakeUs fmp = us(StockSource.FMP, Map.of("AAPL", usQuote("애플", StockSource.FMP)));
        service(List.of(), List.of(fmp), resolver(new ResolvedStock("US", "STOCK", "AAPL", "애플")))
                .answer("애플").map(Answer::quote);

        assertThat(fmp.askedSymbols).containsExactly(new UsSymbol("AAPL", "애플"));
    }

    // --- 브리핑 (설정에 박힌 목록) ---

    @Test
    @DisplayName("설정된 종목·지수·미국 심볼은 설정 순서를 지킨다")
    void keepsConfiguredOrder() {
        FakeDomestic kis = domestic(StockSource.KIS,
                Map.of("005930", krStock("삼성전자", "268500", StockSource.KIS),
                        "000660", krStock("SK하이닉스", "1120000", StockSource.KIS)),
                Map.of("코스피", krStock("코스피", "6869", StockSource.KIS),
                        "코스닥", krStock("코스닥", "857", StockSource.KIS)));
        FakeUs kisUs = us(StockSource.KIS,
                Map.of("^IXIC", usQuote("나스닥", StockSource.KIS),
                        "AAPL", usQuote("애플", StockSource.KIS)));
        StockService service = service(List.of(kis), List.of(kisUs), noResolver());

        assertThat(service.answersOf(List.of("005930", "000660")))
                .extracting(answer -> answer.quote().name()).containsExactly("삼성전자", "SK하이닉스");
        assertThat(service.indicesOf(List.of(KOSPI, new Index("코스닥", "1001"))))
                .extracting(StockQuote::name).containsExactly("코스피", "코스닥");
        assertThat(service.usAnswersOf(List.of(
                new UsSymbol("^IXIC", "나스닥"), new UsSymbol("AAPL", "애플"))))
                .extracting(answer -> answer.quote().name()).containsExactly("나스닥", "애플");
    }

    @Test
    @DisplayName("하나가 죽어도 나머지는 나온다 — 오타 하나가 발송 전체를 막으면 안 된다")
    void survivesPartialFailure() {
        FakeDomestic kis = domestic(StockSource.KIS,
                Map.of("005930", krStock("삼성전자", "268500", StockSource.KIS)),
                Map.of("코스피", krStock("코스피", "6869", StockSource.KIS)));
        FakeUs kisUs = us(StockSource.KIS, Map.of("AAPL", usQuote("애플", StockSource.KIS)));
        StockService service = service(List.of(kis), List.of(kisUs), noResolver());

        assertThat(service.answersOf(List.of("005930", "999999")))
                .extracting(answer -> answer.quote().name()).containsExactly("삼성전자");
        assertThat(service.indicesOf(List.of(KOSPI, new Index("없는지수", "9999"))))
                .extracting(StockQuote::name).containsExactly("코스피");
        assertThat(service.usAnswersOf(List.of(
                new UsSymbol("AAPL", "애플"), new UsSymbol("BAD", "없는것"))))
                .extracting(answer -> answer.quote().name()).containsExactly("애플");
    }

    @Test
    @DisplayName("이름 없는 지수 해석은 지수 조회를 건너뛴다 — null 키가 kisStock 브레이커 안에서 NPE를 내던 자리다")
    void skipsTheIndexLookupWhenTheLlmGaveNoName() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of(), Map.of());
        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "INDEX", "0001", null)));

        assertThat(service.answer("지수").map(Answer::quote)).isEmpty();
        assertThat(kis.askedIndex).as("열쇠가 없으면 부르지 않는다").isEmpty();
    }

    // --- 색인(KIS 종목 마스터) ---

    private static final Listing TIME_NASDAQ = new Listing("426030", "TIME 미국나스닥100액티브", "EF", 24944);
    private static final Listing KODEX_NASDAQ = new Listing("379810", "KODEX 미국나스닥100", "EF", 93294);
    private static final Listing NAVER = new Listing("035420", "NAVER", "ST", 400000);
    private static final Listing SAMSUNG = new Listing("005930", "삼성전자", "ST", 15551101);

    @Test
    @DisplayName("LLM이 상장명만 주면 색인이 코드를 찾고 1순위가 실시간을 준다 — 차트 열쇠까지 손에 들어온다")
    void findsADomesticEtfByListedNameThenQuotesRealtime() {
        FakeDomestic kis = domestic(StockSource.KIS,
                Map.of("426030", krStock("TIME 미국나스닥100액티브", "45500", StockSource.KIS)));
        RecordingNames names = new RecordingNames(Map.of());
        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", null, "TIME 미국나스닥100액티브")), names,
                listings(TIME_NASDAQ, KODEX_NASDAQ));

        Answer answer = service.answer("타임나스닥100").orElseThrow();

        assertThat(answer.quote().name()).isEqualTo("TIME 미국나스닥100액티브");
        assertThat(answer.quote().realtime()).as("색인이 코드를 주므로 KIS 실시간이다").isTrue();
        assertThat(answer.series()).as("코드가 있으니 차트가 붙는다").isEqualTo(Series.domesticStock("426030"));
        assertThat(kis.asked).containsExactly("426030");
        assertThat(names.asked).as("색인에서 찾았으면 공공데이터포털은 부르지 않는다").isEmpty();
    }

    @Test
    @DisplayName("LLM이 이웃 종목의 코드를 주면 이름이 이긴다 — 삼성전자우 코드에 '삼성전자'면 삼성전자다")
    void trustsTheNameWhenTheCodeIsItsLongerNeighbour() {
        Listing preferred = new Listing("005935", "삼성전자우", "ST", 1200000);
        FakeDomestic kis = domestic(StockSource.KIS, Map.of(
                "005930", krStock("삼성전자", "268500", StockSource.KIS),
                "005935", krStock("삼성전자우", "221000", StockSource.KIS)));
        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", "005935", "삼성전자")),
                new RecordingNames(Map.of()), listings(SAMSUNG, preferred));

        assertThat(service.answer("삼전").orElseThrow().quote().name()).isEqualTo("삼성전자");
        assertThat(kis.asked).containsExactly("005930");
    }

    @Test
    @DisplayName("색인이 ETF라고 알려 주면 그 사실을 클라이언트에 넘긴다 — 목표가는 건너뛰고 배당은 묻는다")
    void tellsTheClientWhenTheIndexRecognisesAFund() {
        // ⚠️ ETF라고 전망 조회를 통째로 건너뛰지 않는다 — 예탁원 배당일정은 ETF에도 분배금을 준다
        //    (실측 2026-09-08, ±180일 창 — KODEX 200(069500) 두 행). 플래그만 넘기고 무엇을 건너뛸지는 클라이언트가 정한다
        FakeDomestic kis = domestic(StockSource.KIS, Map.of(
                "426030", krStock("TIME 미국나스닥100액티브", "45500", StockSource.KIS),
                "005930", krStock("삼성전자", "268500", StockSource.KIS)));
        Map<String, Boolean> askedOutlook = new java.util.LinkedHashMap<>();
        StockService service = new StockService(List.of(kis), List.of(), new RecordingNames(Map.of()),
                listings(TIME_NASDAQ, SAMSUNG), resolver(null),
                (code, fund) -> {
                    askedOutlook.put(code, fund);
                    return StockOutlook.NONE;
                }, symbol -> StockOutlook.NONE, symbol -> null, null);

        assertThat(service.answer("TIME 미국나스닥100액티브")).isPresent();
        assertThat(askedOutlook).as("ETF에도 묻는다 — 분배금이 그 응답에 온다").containsEntry("426030", true);

        assertThat(service.answer("삼성전자")).isPresent();
        assertThat(askedOutlook).as("기업에는 거짓을 준다 — 목표가를 낼 주체가 있다")
                .containsEntry("005930", false);

        // ⚠️ **코드로 물은 경로도 잡는다.** 위 둘은 이름 검색(byListing)만 지난다 — 코드 경로가
        //    true를 주면 모든 /stock 005930과 브리핑 국내 종목이 **목표가를 조용히 잃고** 그 반쪽이
        //    12시간 캐시된다. 코드만 있는 경로는 그룹을 모르므로 거짓이 맞다
        askedOutlook.clear();
        assertThat(service.answer("005930")).isPresent();
        assertThat(askedOutlook).as("코드로 물어도 기업이면 거짓이다 — 목표가를 잃으면 안 된다")
                .containsEntry("005930", false);

        // 코드로 물어도 색인이 ETF라고 알면 그렇게 넘긴다 — 0행이 뻔한 투자의견에 KIS 1초를 쓰지 않는다
        askedOutlook.clear();
        assertThat(service.answer("426030")).isPresent();
        assertThat(askedOutlook).containsEntry("426030", true);
    }

    @Test
    @DisplayName("LLM의 코드와 이름이 다른 종목이면 이름을 믿는다 — 존재하는 틀린 코드는 시세가 걸러 주지 않는다")
    void trustsTheNameWhenTheLlmCodeNamesAnotherListing() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of(
                "379810", krStock("KODEX 미국나스닥100", "12000", StockSource.KIS),
                "426030", krStock("TIME 미국나스닥100액티브", "45500", StockSource.KIS)));
        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", "379810", "TIME 미국나스닥100액티브")),
                new RecordingNames(Map.of()), listings(TIME_NASDAQ, KODEX_NASDAQ));

        assertThat(service.answer("타임나스닥100").map(Answer::quote).orElseThrow().name()).isEqualTo("TIME 미국나스닥100액티브");
        assertThat(kis.asked).as("지어낸 코드로는 조회하지 않는다 — KODEX가 답으로 나갈 뻔한 자리다")
                .containsExactly("426030");
    }

    @Test
    @DisplayName("이름이 어긋나도 이름으로 못 찾으면 코드를 쓴다 — 네이버는 상장명이 NAVER라 이름 경로가 전부 빈손이다")
    void fallsBackToTheCodeWhenTheNameFindsNothing() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of("035420", krStock("NAVER", "230000", StockSource.KIS)));
        RecordingNames names = new RecordingNames(Map.of());
        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", "035420", "네이버")), names, listings(NAVER, SAMSUNG));

        assertThat(service.answer("네이버").map(Answer::quote).orElseThrow().name()).isEqualTo("NAVER");
        assertThat(names.asked)
                .as("코드가 일반 종목이면 이름은 딱 맞는 상장만 본다 — 공공데이터포털 부분일치는 형제 회사를 집는다")
                .isEmpty();
        assertThat(kis.asked).containsExactly("035420");
    }

    @Test
    @DisplayName("색인을 못 받아도 검색은 산다 — 공공데이터포털 이름 검색이 다음 수다")
    void survivesAListingsOutage() {
        RecordingNames names = new RecordingNames(Map.of("삼성전자", krStock("삼성전자", "268500", StockSource.DATA_GO)));
        StockListings dead = ServiceStubs.listingsOf(() -> {
            throw new IllegalStateException("kisMaster 브레이커 열림");
        });
        StockService service = service(List.of(domestic(StockSource.KIS, Map.of())), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", null, "삼성전자")), names, dead);

        assertThat(service.answer("삼성전자").map(Answer::quote).orElseThrow().source()).isEqualTo(StockSource.DATA_GO);
    }

    @Test
    @DisplayName("LLM이 죽어도 원문이 상장명이면 색인이 찾는다 — 전일 종가가 아니라 실시간이 나간다")
    void findsTheRawQueryInTheListingsWhenTheLlmIsDead() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of("005930", krStock("삼성전자", "268500", StockSource.KIS)));
        RecordingNames names = new RecordingNames(Map.of("삼성전자", krStock("삼성전자", "274500", StockSource.DATA_GO)));
        StockService service = service(List.of(kis), List.of(), noResolver(), names, listings(SAMSUNG));

        StockQuote quote = service.answer("삼성전자 etf").map(Answer::quote).orElseThrow();

        assertThat(quote.source()).as("군더더기 etf를 뗀 형태가 색인에 걸린다").isEqualTo(StockSource.KIS);
        assertThat(names.asked).isEmpty();
    }

    @Test
    @DisplayName("영숫자 6자 종목코드도 코드다 — 0019K0(TIME 미국나스닥100채권혼합50액티브)을 KIS는 받는다")
    void acceptsAlphanumericStockCodes() {
        FakeDomestic kis = domestic(StockSource.KIS,
                Map.of("0019K0", krStock("TIME 미국나스닥100채권혼합50액티브", "13215", StockSource.KIS)));
        StockService service = service(List.of(kis), List.of(), explodingResolver());

        for (String query : List.of("0019K0", "0019k0", "0019K0 주가")) {
            assertThat(service.answer(query).map(Answer::quote)).as("입력 '%s'", query).isPresent();
        }
        assertThat(kis.asked).as("소문자로 정규화됐어도 KIS에는 대문자로 간다").containsOnly("0019K0");
    }

    // --- 입력 → 엉뚱한 답 (2026-10-03 전수 점검) ---

    private static final Listing TIGER_200 = new Listing("102110", "TIGER 200", "EF", 80000);
    private static final Listing KODEX_KOSPI = new Listing("226490", "KODEX 코스피", "EF", 9000);
    private static final Listing POSCO_HOLDINGS = new Listing("005490", "POSCO홀딩스", "ST", 250000);
    private static final Listing POSCO_FUTURE = new Listing("003670", "포스코퓨처엠", "ST", 900000);

    @Test
    @DisplayName("한 글자 검색어는 이름에 그 글자가 든 아무 ETF가 되지 않는다 — /s 2가 TIGER 200이면 틀린 값이다")
    void neverAnswersASingleCharacterWithAPartialMatch() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of("102110", krStock("TIGER 200", "50000", StockSource.KIS)));
        StockService service = service(List.of(kis), List.of(), noResolver(), new RecordingNames(Map.of()),
                listings(TIGER_200));

        assertThat(service.answer("2").map(Answer::quote)).isEmpty();
        assertThat(kis.asked).isEmpty();
    }

    @Test
    @DisplayName("LLM 없이 친 「코스피」는 지수다 — 색인 부분일치로 가면 KODEX 코스피 ETF가 나간다")
    void routesAKnownIndexNameToTheIndexWithoutTheLlm() {
        StockQuote kospi = new StockQuote("코스피", new Price(new BigDecimal("6869.83")), null,
                StockQuote.Money.NONE, StockQuote.Market.DOMESTIC, StockSource.KIS, AT, true);
        FakeDomestic kis = new FakeDomestic(StockSource.KIS,
                Map.of("226490", krStock("KODEX 코스피", "40000", StockSource.KIS)), Map.of("코스피", kospi));
        StockService service = service(List.of(kis), List.of(), noResolver(), new RecordingNames(Map.of()),
                listings(KODEX_KOSPI));

        assertThat(service.answer("코스피").map(Answer::quote).orElseThrow().name()).isEqualTo("코스피");
        assertThat(kis.asked).as("ETF 시세는 묻지 않는다").isEmpty();
    }

    @Test
    @DisplayName("상장 이름이나 지수 이름을 그대로 치면 LLM을 기다리지 않는다 — 색인이 이미 답을 안다")
    void answersAnExactNameWithoutTheLlm() {
        StockQuote kospi = new StockQuote("코스피", new Price(new BigDecimal("6869.83")), null,
                StockQuote.Money.NONE, StockQuote.Market.DOMESTIC, StockSource.KIS, AT, true);
        FakeDomestic kis = new FakeDomestic(StockSource.KIS,
                Map.of("005930", krStock("삼성전자", "268500", StockSource.KIS)), Map.of("코스피", kospi));
        StockService service = service(List.of(kis), List.of(), untouchableResolver(), new RecordingNames(Map.of()),
                listings(SAMSUNG, KODEX_KOSPI));

        for (String typed : List.of("삼성전자", "삼성전자 주가", " 삼성 전자 ")) {
            Answer answer = service.answer(typed).orElseThrow();
            assertThat(answer.quote().name()).as(typed).isEqualTo("삼성전자");
            assertThat(answer.series()).as("차트도 붙는다").isEqualTo(Series.domesticStock("005930"));
        }
        assertThat(service.answer("코스피").map(Answer::quote).orElseThrow().name()).isEqualTo("코스피");
    }

    @Test
    @DisplayName("이름이 딱 맞지 않거나 영문이면 LLM에게 묻는다 — 부분일치는 「애플」을 PLUS 애플채권혼합으로 만든다")
    void stillAsksTheLlmUnlessAKoreanNameMatchesExactly() {
        Listing bond = new Listing("447770", "PLUS 애플채권혼합", "EF", 1000);
        Listing english = new Listing("035420", "PATH", "ST", 5000);
        FakeDomestic kis = domestic(StockSource.KIS, Map.of(
                "447770", krStock("PLUS 애플채권혼합", "12000", StockSource.KIS),
                "035420", krStock("PATH", "230000", StockSource.KIS)));
        FakeUs fmp = us(StockSource.FMP, Map.of("AAPL", usQuote("애플", StockSource.FMP),
                "PATH", usQuote("유아이패스", StockSource.FMP)));

        assertThat(service(List.of(kis), List.of(fmp), resolver(new ResolvedStock("US", "STOCK", "AAPL", "애플")),
                new RecordingNames(Map.of()), listings(bond, english))
                .answer("애플").map(Answer::quote).orElseThrow().name()).isEqualTo("애플");
        assertThat(service(List.of(kis), List.of(fmp), resolver(new ResolvedStock("US", "STOCK", "PATH", "유아이패스")),
                new RecordingNames(Map.of()), listings(bond, english))
                .answer("path").map(Answer::quote).orElseThrow().name()).isEqualTo("유아이패스");
    }

    @Test
    @DisplayName("「코스피 etf」는 지수가 아니다 — etf는 뗄 군더더기가 아니라 LLM이 ETF를 고를 단서다")
    void leavesAnEtfQueryToTheLlm() {
        StockQuote kospi = new StockQuote("코스피", new Price(new BigDecimal("6869.83")), null,
                StockQuote.Money.NONE, StockQuote.Market.DOMESTIC, StockSource.KIS, AT, true);
        FakeDomestic kis = new FakeDomestic(StockSource.KIS,
                Map.of("226490", krStock("KODEX 코스피", "40000", StockSource.KIS)), Map.of("코스피", kospi));
        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", "226490", "KODEX 코스피")), new RecordingNames(Map.of()),
                listings(KODEX_KOSPI));

        for (String typed : List.of("코스피 etf", "코스피 ETF 주가")) {
            assertThat(service.answer(typed).map(Answer::quote).orElseThrow().name()).as(typed).isEqualTo("KODEX 코스피");
        }
    }

    @Test
    @DisplayName("이름이 딱 맞는 지수의 시세가 장애면 「잠시 후 다시」다 — 부분일치로 내려가 KODEX 코스피 ETF가 나가면 틀린 값이다")
    void neverFallsToAPartialMatchWhenTheExactIndexIsDown() {
        DomesticStockClient kis = new DomesticStockClient() {
            @Override
            public StockSource source() {
                return StockSource.KIS;
            }

            @Override
            public StockQuote stock(String code) {
                return krStock("KODEX 코스피", "40000", StockSource.KIS);
            }

            @Override
            public StockQuote index(Index index) {
                throw new IllegalStateException("연결 거부");
            }

            @Override
            public boolean knowsIndex(String name) {
                return name.equals("코스피");
            }
        };
        StockService service = service(List.of(kis), List.of(), resolver(null), new RecordingNames(Map.of()),
                listings(KODEX_KOSPI));

        assertThatThrownBy(() -> service.answer("코스피")).isInstanceOf(Unavailable.class);
    }

    @Test
    @DisplayName("코드가 일반 종목을 가리키면 이름의 부분일치가 코드를 이기지 못한다 — 「포스코」가 포스코퓨처엠이 되던 것")
    void keepsTheCodeWhenTheNameOnlyMatchesASibling() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of(
                "005490", krStock("POSCO홀딩스", "300000", StockSource.KIS),
                "003670", krStock("포스코퓨처엠", "200000", StockSource.KIS)));
        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "STOCK", "005490", "포스코")), new RecordingNames(Map.of()),
                listings(POSCO_HOLDINGS, POSCO_FUTURE));

        assertThat(service.answer("포스코").map(Answer::quote).orElseThrow().name()).isEqualTo("POSCO홀딩스");
    }

    @Test
    @DisplayName("LLM이 ETF를 지수로 잘못 읽어도 이름이 딱 맞는 상장이 있으면 그것을 답한다")
    void recoversAnEtfMisreadAsAnIndex() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of("226490", krStock("KODEX 코스피", "40000", StockSource.KIS)));
        StockService service = service(List.of(kis), List.of(),
                resolver(new ResolvedStock("KR", "INDEX", null, "KODEX 코스피")), new RecordingNames(Map.of()),
                listings(KODEX_KOSPI));

        assertThat(service.answer("코덱스 코스피").map(Answer::quote).orElseThrow().name()).isEqualTo("KODEX 코스피");
    }

    @Test
    @DisplayName("미국 시세의 이름은 부른 쪽 것이다 — 출처 캐시에 남은 다른 이름이 새지 않는다")
    void namesTheUsQuoteAfterTheCaller() {
        FakeUs kis = us(StockSource.KIS, Map.of("AAPL", usQuote("AAPL", StockSource.KIS)));
        StockService service = service(List.of(), List.of(kis),
                resolver(new ResolvedStock("US", "STOCK", "AAPL", "애플")));

        assertThat(service.answer("애플").map(Answer::quote).orElseThrow().name()).isEqualTo("애플");
    }

    @Test
    @DisplayName("미국 지수는 영문 이름을 그대로 쓴다 — 「^GSPC」는 이름이 아니다")
    void keepsTheEnglishNameOfAUsIndex() {
        FakeUs kis = us(StockSource.KIS, Map.of("^GSPC", usQuote("^GSPC", StockSource.KIS)));
        StockService service = service(List.of(), List.of(kis),
                resolver(new ResolvedStock("US", "INDEX", "^GSPC", "S&P 500")));

        assertThat(service.answer("s&p500").map(Answer::quote).orElseThrow().name()).isEqualTo("S&P 500");
    }

    @Test
    @DisplayName("LLM이 이름을 「null」 글자로 주면 이름이 없는 것이다 — 지수 제목이 「null」로 나갔다")
    void neverTitlesAUsIndexNull() {
        FakeUs kis = us(StockSource.KIS, Map.of("^GSPC", usQuote("^GSPC", StockSource.KIS)));
        StockService service = service(List.of(), List.of(kis),
                resolver(new ResolvedStock("US", "INDEX", "^GSPC", "null")));

        assertThat(service.answer("s&p500").map(Answer::quote).orElseThrow().name()).isEqualTo("^GSPC");
    }

    @Test
    @DisplayName("공공데이터포털 이름 검색에는 친 표기를 먼저, 그다음 군더더기를 뗀 형태를 보낸다")
    void asksTheNameSearchWithTheTypedSpelling() {
        RecordingNames names = new RecordingNames(Map.of("하이닉스", krStock("SK하이닉스", "200000", StockSource.DATA_GO)));
        StockService service = service(List.of(), List.of(), noResolver(), names);

        assertThat(service.answer("하이닉스 주가").map(Answer::quote).orElseThrow().name()).isEqualTo("SK하이닉스");
        assertThat(names.asked).first().isEqualTo("하이닉스 주가");
    }

    @Test
    @DisplayName("해석기 캐시가 던져도 원문으로 찾는다 — Redis가 죽었다고 /stock이 「못 찾음」이 되지 않는다")
    void searchesTheRawQueryWhenTheResolverThrows() {
        FakeDomestic kis = domestic(StockSource.KIS, Map.of("005930", krStock("삼성전자", "268500", StockSource.KIS)));
        StockResolver broken = new StockResolver(null, null) {
            @Override
            public Optional<ResolvedStock> resolve(String normalizedQuery) {
                throw new IllegalStateException("Redis connection refused");
            }
        };
        StockService service = service(List.of(kis), List.of(), broken, new RecordingNames(Map.of()), listings(SAMSUNG));

        assertThat(service.answer("삼성전자").map(Answer::quote).orElseThrow().name()).isEqualTo("삼성전자");
    }

    // --- 해석기 장애 (실물 감사 2026-10-14 — Gemini 타임아웃·503 중) ---

    private static final Listing PLUS_APPLE_BOND = new Listing("0080Y0", "PLUS 애플채권혼합", "EF", 1200);

    @Test
    @DisplayName("해석기가 죽었을 때 원문의 부분일치는 답이 아니다 — 「애플」이 PLUS 애플채권혼합 ETF로 나가던 것")
    void neverAnswersAPartialMatchWhileTheResolverIsDown() {
        StockQuote etf = krStock("PLUS 애플채권혼합", "10500", StockSource.KIS);
        FakeDomestic kis = domestic(StockSource.KIS, Map.of(PLUS_APPLE_BOND.code(), etf));
        // 공공데이터포털 likeItmsNm도 부분일치다 — 같은 ETF를 시총 1위로 준다
        RecordingNames names = new RecordingNames(Map.of("애플",
                krStock("PLUS 애플채권혼합", "10450", StockSource.DATA_GO)));
        StockService service = service(List.of(kis), List.of(), deadResolver(), names,
                listings(PLUS_APPLE_BOND, SAMSUNG));

        assertThatThrownBy(() -> service.answer("애플"))
                .as("틀린 값보다 「잠시 후 다시」다 — 해석기가 살아 있었다면 AAPL이었다")
                .isInstanceOf(Unavailable.class);
        assertThat(kis.asked).as("부분일치한 ETF의 시세를 묻지 않는다").isEmpty();
    }

    @Test
    @DisplayName("해석기가 죽고 원문으로도 못 찾으면 「못 찾음」이 아니라 장애다 — 「네이버」는 상장명이 NAVER다")
    void signalsAnOutageWhenTheResolverIsDownAndNothingAnswers() {
        // 진짜 해석기에 죽은 Gemini를 단다 — 해석기가 실패를 빈손으로 삼키던 것이 이 버그의 뿌리다
        StockService service = service(List.of(domestic(StockSource.KIS, Map.of())), List.of(),
                new StockResolver(TestGemini.failing(), new ObjectMapper()),
                new RecordingNames(Map.of()), listings(NAVER, SAMSUNG));

        assertThatThrownBy(() -> service.answer("네이버")).isInstanceOf(Unavailable.class);
    }

    @Test
    @DisplayName("해석기가 죽어도 이름이 딱 맞으면 답한다 — 색인이 죽었으면 공공데이터포털의 딱 맞는 이름까지")
    void stillAnswersAnExactNameWhileTheResolverIsDown() {
        RecordingNames names = new RecordingNames(Map.of("삼성전자", krStock("삼성전자", "268500", StockSource.DATA_GO)));
        StockListings deadIndex = ServiceStubs.listingsOf(() -> {
            throw new IllegalStateException("종목 마스터 다운로드 실패");
        });
        StockService service = service(List.of(), List.of(), deadResolver(), names, deadIndex);

        assertThat(service.answer("삼성전자").map(Answer::quote).orElseThrow().name()).isEqualTo("삼성전자");
    }

    // --- 스텁 ---

    private static StockService service(List<DomesticStockClient> domestic, List<UsStockClient> us,
                                        StockResolver resolver) {
        return service(domestic, us, resolver, new RecordingNames(Map.of()));
    }

    private static StockService service(List<DomesticStockClient> domestic, List<UsStockClient> us,
                                        StockResolver resolver, DataGoStockClient names) {
        return service(domestic, us, resolver, names, ServiceStubs.listingsOf(List::of));
    }

    private static StockService service(List<DomesticStockClient> domestic, List<UsStockClient> us,
                                        StockResolver resolver, DataGoStockClient names,
                                        StockListings listings) {
        // 전망은 여기서 보지 않는다 — KisDomesticOutlookClientTest가 본다
        return new StockService(domestic, us, names, listings, resolver,
                (code, fund) -> StockOutlook.NONE, symbol -> StockOutlook.NONE, symbol -> null, null);
    }

    private static StockListings listings(Listing... listings) {
        return ServiceStubs.listingsOf(() -> List.of(listings));
    }

    /** 공공데이터포털 주식 API가 죽은 모양 — dataGo 브레이커가 열렸거나 5xx다. HTTP는 타지 않는다. */
    private static StockPriceApi deadStockApi() {
        return new StockPriceApi(RestClient.builder(), TestProperties.offline(), Clock.systemUTC(), null) {
            @Override
            public List<StockPrice> searchByName(String name) {
                throw new IllegalStateException("공공데이터포털 조회 실패 (dataGo 브레이커 열림)");
            }
        };
    }

    /** ETF API도 죽은 모양 — 활용신청 전의 403이 늘 이 모양이다. */
    private static EtfPriceApi deadEtfApi() {
        return new EtfPriceApi(RestClient.builder(), TestProperties.offline(), Clock.systemUTC(), null) {
            @Override
            public List<StockPrice> searchByName(String name) {
                throw new IllegalStateException("공공데이터포털 조회 실패 (403 SERVICE_KEY_IS_NOT_REGISTERED_ERROR)");
            }
        };
    }

    private static FakeDomestic domestic(StockSource source, Map<String, StockQuote> stocks) {
        return domestic(source, stocks, Map.of());
    }

    private static FakeDomestic domestic(StockSource source, Map<String, StockQuote> stocks,
                                         Map<String, StockQuote> indices) {
        return new FakeDomestic(source, stocks, indices);
    }

    private static FakeUs us(StockSource source, Map<String, StockQuote> quotes) {
        return new FakeUs(source, quotes);
    }

    /** 무엇을 물어도 장애로 던지는 출처 — 「모른다」({@link StockClient.NotFound})가 아니다. */
    private static DomesticStockClient down(StockSource source) {
        return new DomesticStockClient() {
            @Override
            public StockSource source() {
                return source;
            }

            @Override
            public StockQuote stock(String code) {
                throw new IllegalStateException("연결 거부");
            }

            @Override
            public StockQuote index(Index index) {
                throw new IllegalStateException("연결 거부");
            }
        };
    }

    /** {@link #down(StockSource)}의 미국판. */
    private static UsStockClient downUs(StockSource source) {
        return new UsStockClient() {
            @Override
            public StockSource source() {
                return source;
            }

            @Override
            public StockQuote quote(UsSymbol symbol) {
                throw new IllegalStateException("연결 거부");
            }
        };
    }

    /** 모르는 것은 <b>{@link StockClient.NotFound}로 던진다</b> — SPI 계약이 그렇고, 그래야 이중화가 폴백한다. */
    private static final class FakeDomestic implements DomesticStockClient {
        private final StockSource source;
        private final Map<String, StockQuote> stocks;
        private final Map<String, StockQuote> indices;
        private final List<String> asked = new ArrayList<>();
        private final List<Index> askedIndex = new ArrayList<>();

        private FakeDomestic(StockSource source, Map<String, StockQuote> stocks,
                             Map<String, StockQuote> indices) {
            this.source = source;
            this.stocks = stocks;
            this.indices = indices;
        }

        @Override
        public StockSource source() {
            return source;
        }

        @Override
        public StockQuote stock(String code) {
            asked.add(code);
            return require(stocks.get(code), code);
        }

        @Override
        public StockQuote index(Index index) {
            askedIndex.add(index);
            return require(indices.get(index.name()), index.name());
        }

        @Override
        public boolean knowsIndex(String name) {
            return indices.containsKey(name);
        }

        private static StockQuote require(StockQuote quote, String what) {
            if (quote == null) {
                throw new StockClient.NotFound("'" + what + "' 시세가 없습니다");
            }
            return quote;
        }
    }

    private static final class FakeUs implements UsStockClient {
        private final StockSource source;
        private final Map<String, StockQuote> quotes;
        private final List<String> asked = new ArrayList<>();
        private final List<UsSymbol> askedSymbols = new ArrayList<>();

        private FakeUs(StockSource source, Map<String, StockQuote> quotes) {
            this.source = source;
            this.quotes = quotes;
        }

        @Override
        public StockSource source() {
            return source;
        }

        @Override
        public StockQuote quote(UsSymbol symbol) {
            asked.add(symbol.symbol());
            askedSymbols.add(symbol);
            StockQuote found = quotes.get(symbol.symbol());
            if (found == null) {
                throw new StockClient.NotFound("'" + symbol.symbol() + "' 심볼이 없습니다");
            }
            return found;
        }
    }

    /**
     * 이름 검색은 이중화되지 않으므로 SPI가 아니다 — 없으면 빈손이지 예외가 아니다
     * (그 구분은 {@code DataGoStockClientTest}가 본다).
     */
    private static class RecordingNames extends DataGoStockClient {
        private final Map<String, StockQuote> answers;
        private final List<String> asked = new ArrayList<>();

        private RecordingNames(Map<String, StockQuote> answers) {
            super(null, null, null);
            this.answers = answers;
        }

        @Override
        public Optional<StockQuote> byName(String name) {
            asked.add(name);
            return Optional.ofNullable(answers.get(name));
        }
    }

    /** 부르면 실패하는 해석기 — 색인이 아는 이름에 Gemini를 기다리지 않는지 본다. */
    private static StockResolver untouchableResolver() {
        return new StockResolver(null, null) {
            @Override
            public Optional<ResolvedStock> resolve(String normalizedQuery) {
                throw new AssertionError("LLM을 불렀다: " + normalizedQuery);
            }
        };
    }

    /** LLM 대신 정해진 답을 준다. 프롬프트 품질은 실물 스모크에서 본다. */
    private static StockResolver resolver(ResolvedStock answer) {
        return new StockResolver(null, null) {
            @Override
            public Optional<ResolvedStock> resolve(String normalizedQuery) {
                return Optional.ofNullable(answer);
            }
        };
    }

    /** LLM이 종목을 특정하지 못한 상태 — 죽은 것({@link #deadResolver})과 다르다. */
    private static StockResolver noResolver() {
        return resolver(null);
    }

    /** LLM이 죽은 상태 — 해석기는 빈손이 아니라 예외로 알린다(LlmJson). */
    private static StockResolver deadResolver() {
        return new StockResolver(null, null) {
            @Override
            public Optional<ResolvedStock> resolve(String normalizedQuery) {
                throw new IllegalStateException("LLM 해석 실패: 타임아웃");
            }
        };
    }

    /** 불리면 안 되는 상태 — 해석할 것이 없는 입력에 Gemini가 나가면 여기서 드러난다. */
    private static StockResolver explodingResolver() {
        return new StockResolver(null, null) {
            @Override
            public Optional<ResolvedStock> resolve(String normalizedQuery) {
                throw new AssertionError("해석이 필요 없는 입력에 LLM을 불렀습니다: " + normalizedQuery);
            }
        };
    }
}
