package io.saiden.economyhelper.crypto.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.saiden.economyhelper.crypto.adapter.out.binance.BinanceApi;
import io.saiden.economyhelper.crypto.adapter.out.binance.BinanceBanGate;
import io.saiden.economyhelper.crypto.adapter.out.llm.CryptoResolver;
import io.saiden.economyhelper.crypto.adapter.out.upbit.UpbitApi;
import io.saiden.economyhelper.crypto.application.port.out.BinanceClient;
import io.saiden.economyhelper.crypto.application.port.out.UpbitClient;
import io.saiden.economyhelper.crypto.domain.BinancePrice;
import io.saiden.economyhelper.crypto.domain.CryptoQuote;
import io.saiden.economyhelper.crypto.domain.ResolvedCoin;
import io.saiden.economyhelper.crypto.domain.UpbitMarket;
import io.saiden.economyhelper.crypto.domain.UpbitTicker;
import io.saiden.economyhelper.shared.domain.Price;
import io.saiden.economyhelper.testsupport.TestProperties;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * 두 갈래를 함께 고정한다.
 *
 * <p><b>LLM 폴백(업비트 이름 매칭)</b> — 동명 후보를 24시간 거래대금으로 가른다. 아래 값들은
 * 2026-08-12 업비트 실측이다. 비트·이더·리플 셋 다 <b>이름만 보면 오답이 앞에 왔고</b>,
 * 거래대금으로는 전부 정답이 나왔다. LLM이 죽어도 이 경로가 남아 있어야 하는 근거다.
 *
 * <p><b>LLM 경로</b> — 티커 하나로 두 거래소를 각각 물어, 한쪽에 없어도 다른 쪽을 내보낸다.
 * 그리고 <b>없는 이유를 뭉개지 않는다</b>: {@code NOT_LISTED}(영영 없음)와
 * {@code FAILED}(잠시 뒤 다시)를 가르는 것이 이 개편의 요지다.
 */
class CryptoServiceTest {

    /** 업비트가 시각을 안 줄 때 CryptoService가 쓰는 시계 — 얼려 둔다. */
    private static final java.time.Clock FIXED_CLOCK = java.time.Clock.fixed(
            java.time.Instant.parse("2026-08-25T00:00:00Z"), java.time.ZoneOffset.UTC);

    private static final List<UpbitMarket> MARKETS = List.of(
            UpbitMarket.of("KRW-BTC", "비트코인", "Bitcoin"),
            UpbitMarket.of("KRW-BCH", "비트코인캐시", "Bitcoin Cash"),
            UpbitMarket.of("KRW-TAO", "비트텐서", "Bittensor"),
            UpbitMarket.of("KRW-ARB", "아비트럼", "Arbitrum"),
            UpbitMarket.of("KRW-ETH", "이더리움", "Ethereum"),
            UpbitMarket.of("KRW-ETHFI", "이더파이", "ether.fi"),
            UpbitMarket.of("KRW-XRP", "엑스알피(리플)", "XRP"),
            UpbitMarket.of("KRW-RLUSD", "리플유에스디", "Ripple USD"));

    /** market -> (현재가, 24h 거래대금). 거래대금은 실측 규모를 그대로 옮겼다. */
    private static final Map<String, BigDecimal[]> TICKERS = Map.of(
            "KRW-BTC", money(89_848_000, 59_143_942_921L),
            "KRW-BCH", money(700_000, 810_104_088L),
            "KRW-TAO", money(400_000, 1_255_354_197L),
            "KRW-ARB", money(500, 1_259_430_482L),
            "KRW-ETH", money(4_400_000, 26_548_949_783L),
            "KRW-ETHFI", money(1_500, 1_321_230_531L),
            "KRW-XRP", money(3_100, 75_923_305_997L),
            "KRW-RLUSD", money(1_400, 20_711_969L));

    private static BigDecimal[] money(long price, long volume) {
        return new BigDecimal[] {BigDecimal.valueOf(price), BigDecimal.valueOf(volume)};
    }

    @Test
    @DisplayName("이름만으로는 오답이 앞에 오는 약칭을 거래대금이 가른다")
    void volumeResolvesAmbiguity() {
        RecordingApi api = new RecordingApi();
        CryptoService service = cryptoService(api);

        // 이름 매칭만 하면 각각 비트코인캐시·이더파이·리플유에스디가 걸렸던 것들이다
        assertThat(service.quote("비트")).get().extracting(CryptoQuote::market).isEqualTo("KRW-BTC");
        assertThat(service.quote("이더")).get().extracting(CryptoQuote::market).isEqualTo("KRW-ETH");
        assertThat(service.quote("리플")).get().extracting(CryptoQuote::market).isEqualTo("KRW-XRP");
    }

    @Test
    @DisplayName("후보 전부를 한 번에 조회한다 — 후보마다 부르면 초당 10회 제한에 닿는다")
    void fetchesAllCandidatesInOneCall() {
        RecordingApi api = new RecordingApi();
        cryptoService(api).quote("비트");

        assertThat(api.tickerCalls).hasSize(1);
        assertThat(api.tickerCalls.get(0)).hasSizeGreaterThan(1);
    }

    @Test
    @DisplayName("현재가와 체결 시각을 그대로 옮긴다")
    void carriesPriceAndTimestamp() {
        CryptoQuote quote = cryptoService(new RecordingApi()).quote("비트코인").orElseThrow();

        assertThat(quote.name()).isEqualTo("비트코인");
        assertThat(quote.upbit().price().value()).isEqualByComparingTo("89848000");
    }

    @Test
    @DisplayName("걸리는 코인이 없으면 빈 결과 — 아무거나 돌려주면 사용자가 오해한다")
    void returnsEmptyWhenNothingMatches() {
        CryptoService service = cryptoService(new RecordingApi());

        assertThat(service.quote("없는코인zzz")).isEmpty();
        assertThat(service.quote("")).isEmpty();
        assertThat(service.quote(null)).isEmpty();
    }

    @Test
    @DisplayName("업비트가 죽어도 브리핑은 예외를 밖으로 내보내지 않는다 — 코인 통만 빠지고 나머지 통은 나간다")
    void degradesWhenUpbitFails() {
        assertThat(cryptoService(deadMarketList()).quotesOf(List.of("KRW-BTC"))).isEmpty();
    }

    @Test
    @DisplayName("업비트 마켓 목록이 죽고 LLM도 못 가리면 「찾지 못했다」가 아니라 장애다 — 목록이 살았다면 한글 이름이 걸렸을 수 있다")
    void signalsAnOutageWhenTheMarketListIsDownAndTheResolverCannotTell() {
        // noResolver는 LLM이 「특정하지 못했다」(빈손)를 준 상태다 — 고장(Failed)은 이미 따로 장애로 던진다
        CryptoService service = cryptoService(deadMarketList(), Map.of(), noResolver());

        // 웹훅이 「잠시 후 다시」로 답한다 — 「못 찾음」이면 사용자는 다시 치지 않는다
        assertThatThrownBy(() -> service.quote("비트코인")).isInstanceOf(CryptoService.Unavailable.class);
    }

    @Test
    @DisplayName("/crypto 한 번에 마켓 목록은 한 번만 읽는다 — 이름 매칭·상장 확인이 저마다 읽으면 63KB 캐시 판을 두세 번 푼다")
    void readsTheMarketListOncePerQuote() {
        CountingApi api = new CountingApi();
        CryptoService service = cryptoService(api, Map.of("BTCUSDT", "63703.69", "BNBUSDT", "612.40"),
                resolverOf("BNB"));

        service.quote("비트코인");
        assertThat(api.marketReads).as("업비트 이름 경로").hasValue(1);

        service.quote("바이낸스코인");
        assertThat(api.marketReads).as("LLM 경로 — 상장 확인(quoteOf)이 목록을 다시 읽던 자리").hasValue(2);

        service.quotesOf(List.of("KRW-BTC", "KRW-ETH"));
        assertThat(api.marketReads).as("브리핑 경로는 원래 한 번이다").hasValue(3);
    }

    @Test
    @DisplayName("설정에 박힌 마켓 코드로도 조회한다 — 아침 브리핑이 이 경로를 쓴다")
    void quotesConfiguredMarkets() {
        List<CryptoQuote> quotes =
                cryptoService(new RecordingApi()).quotesOf(List.of("KRW-BTC", "KRW-ETH"));

        assertThat(quotes).extracting(CryptoQuote::market)
                .containsExactlyInAnyOrder("KRW-BTC", "KRW-ETH");
    }

    @Test
    @DisplayName("설정에 같은 마켓이 두 번 있어도 한 번만 적는다 — 코인 통 전체가 빠지면 안 된다")
    void quotesADuplicatedMarketOnce() {
        List<CryptoQuote> quotes =
                cryptoService(new RecordingApi()).quotesOf(List.of("KRW-BTC", "KRW-ETH", "KRW-BTC"));

        assertThat(quotes).extracting(CryptoQuote::market).containsExactly("KRW-BTC", "KRW-ETH");
    }

    @Test
    @DisplayName("업비트에 없는 마켓 코드는 조용히 버린다 — 설정 오타가 발송 전체를 막으면 안 된다")
    void skipsUnknownConfiguredMarkets() {
        RecordingApi api = new RecordingApi();

        assertThat(cryptoService(api).quotesOf(List.of("KRW-BTC", "KRW-없는것")))
                .extracting(CryptoQuote::market).containsExactly("KRW-BTC");
        assertThat(cryptoService(api).quotesOf(List.of("KRW-전부없음"))).isEmpty();
    }

    // --- 바이낸스 ---------------------------------------------------------

    @Test
    @DisplayName("바이낸스가 터져도 업비트 시세는 그대로 나간다 — 거래소를 더했다고 되던 게 안 되면 개악이다")
    void keepsUpbitWhenBinanceIsDown() {
        CryptoService service = cryptoServiceWithDeadBinance(new RecordingApi());

        CryptoQuote quote = service.quote("비트코인").orElseThrow();

        assertThat(quote.upbit().price().value()).isEqualByComparingTo(BigDecimal.valueOf(89_848_000));
        assertThat(quote.binance().state())
                .as("장애는 미상장이 아니다 — 사용자에게 '잠시 뒤 다시'와 '영영 없음'은 다른 말이다")
                .isEqualTo(CryptoQuote.Quote.State.FAILED);
        assertThat(service.quotesOf(List.of("KRW-BTC", "KRW-ETH")))
                .hasSize(2)
                .allSatisfy(each -> assertThat(each.binance().hasPrice()).isFalse());
    }

    @Test
    @DisplayName("바이낸스 값이 있으면 마켓별로 제자리에 붙는다")
    void attachesBinancePriceToMatchingMarket() {
        CryptoService service = cryptoService(new RecordingApi(),
                Map.of("BTCUSDT", "63703.69", "ETHUSDT", "1886.36"));

        assertThat(service.quotesOf(List.of("KRW-BTC", "KRW-ETH")))
                .extracting(CryptoQuote::market, each -> each.binance().price().value())
                .containsExactly(
                        org.assertj.core.api.Assertions.tuple("KRW-BTC", new BigDecimal("63703.69")),
                        org.assertj.core.api.Assertions.tuple("KRW-ETH", new BigDecimal("1886.36")));
    }

    @Test
    @DisplayName("바이낸스에 없는 코인은 그 자리만 비운다 — 다른 코인까지 잃지 않는다")
    void leavesUnlistedCoinsEmpty() {
        CryptoService service = cryptoService(new RecordingApi(), Map.of("BTCUSDT", "63703.69"));

        assertThat(service.quotesOf(List.of("KRW-BTC", "KRW-ETH")))
                .extracting(each -> each.binance().price())
                .containsExactly(new Price(new BigDecimal("63703.69")), null);
    }

    @Test
    @DisplayName("테더는 USDTUSD로 묻는다 — USDTUSDT가 없다고 미상장으로 찍던 자리다")
    void asksBinanceForTetherWithUsdSymbol() {
        UpbitApi upbit = new RecordingApi() {
            @Override
            public List<UpbitMarket> krwMarkets() {
                return List.of(UpbitMarket.of("KRW-USDT", "테더", "Tether"));
            }

            @Override
            public List<UpbitTicker> tickers(List<String> markets) {
                return List.of(new UpbitTicker("KRW-USDT", new Price(BigDecimal.valueOf(1_425)), null, null, null));
            }
        };
        CryptoService service = cryptoService(upbit, Map.of("USDTUSD", "0.99906"));

        CryptoQuote quote = service.quotesOf(List.of("KRW-USDT")).get(0);

        assertThat(quote.binance().price().value()).isEqualByComparingTo("0.99906");
        assertThat(quote.binanceUnit())
                .as("호가가 USD라 원화 환산은 환율로 해야 한다")
                .isEqualTo("USD");
    }

    // --- LLM은 업비트가 못 풀 때만 부른다 -------------------------------------

    @Test
    @DisplayName("업비트 이름이 걸리면 LLM을 부르지 않는다 — 캐시된 목록에 대한 순수 계산이라 공짜다")
    void skipsLlmWhenUpbitNameMatches() {
        CryptoService service = cryptoService(new RecordingApi(), Map.of("BTCUSDT", "63703.69"),
                explodingResolver());

        for (String query : List.of("비트코인", "BTC", "bitcoin", "비트", "비트코인 얼마")) {
            CryptoQuote quote = service.quote(query).orElseThrow();
            assertThat(quote.market()).as("입력 '%s'", query).isEqualTo("KRW-BTC");
            assertThat(quote.binance().price().value()).isEqualByComparingTo("63703.69");
        }
    }

    @Test
    @DisplayName("업비트에 없는 코인도 바이낸스로 답한다 — 이름 매칭만 쓰면 시작조차 못 하던 것들이다")
    void answersCoinsMissingFromUpbit() {
        CryptoService service = cryptoService(new RecordingApi(), Map.of("BNBUSDT", "612.40"),
                resolverOf("BNB"));

        CryptoQuote quote = service.quote("바이낸스코인").orElseThrow();

        assertThat(quote.name())
                .as("업비트 한글명이 없으면 티커다 — LLM에게 '비앤비' 같은 표기를 받아 쓰지 않는다")
                .isEqualTo("BNB");
        assertThat(quote.market()).as("업비트 마켓 코드가 없으므로 비운다").isNull();
        assertThat(quote.upbit().state()).isEqualTo(CryptoQuote.Quote.State.NOT_LISTED);
        assertThat(quote.binance().price().value()).isEqualByComparingTo("612.40");
    }

    @Test
    @DisplayName("업비트가 시각을 안 주면 주입한 시계를 쓴다 — 벽시계를 직접 읽으면 테스트가 못 얼린다")
    void fallsBackToTheInjectedClock() {
        // Instant.now()를 직접 읽으면 업비트에 없는 코인의 「읽은 시각」을 어떤 테스트도 고정할 수 없다
        CryptoQuote quote = cryptoService(new RecordingApi(), Map.of("BNBUSDT", "612.40"),
                resolverOf("BNB")).quote("바이낸스코인").orElseThrow();

        assertThat(quote.at())
                .as("업비트에 없는 코인은 체결 시각이 없다 — 그때 시계가 답한다")
                .isEqualTo(java.time.Instant.parse("2026-08-25T00:00:00Z"));
    }

    @Test
    @DisplayName("업비트 체결 시각을 그대로 쓴다 — 조회 시각으로 덮으면 경로마다 값이 달라진다")
    void carriesUpbitTradeTimestamp() {
        CryptoQuote quote = cryptoService(new RecordingApi(), Map.of("BTCUSDT", "63703.69"),
                explodingResolver()).quote("비트코인").orElseThrow();

        assertThat(quote.at()).isEqualTo(java.time.Instant.ofEpochMilli(1_786_497_710_484L));
    }

    @Test
    @DisplayName("두 거래소 어디에도 없으면 빈 결과 — LLM 환각이 여기서 걸러진다")
    void returnsEmptyWhenNeitherExchangeHasTheTicker() {
        CryptoService service = cryptoService(new RecordingApi(), Map.of(),
                resolverOf("ZZZ"));

        assertThat(service.quote("없는코인zzz")).isEmpty();
    }

    @Test
    @DisplayName("업비트에 안 걸리고 LLM이 죽었으면 「찾지 못했다」가 아니라 장애다 — 실물 감사 2026-10-14")
    void signalsAnOutageWhenTheResolverIsDownAndUpbitHasNoMatch() {
        // 진짜 해석기에 죽은 Gemini를 단다 — 해석기가 실패를 빈손으로 삼키던 것이 이 버그의 뿌리다
        CryptoService service = cryptoService(new RecordingApi(), Map.of(),
                new CryptoResolver(io.saiden.economyhelper.testsupport.TestGemini.failing(),
                        new tools.jackson.databind.ObjectMapper()));

        assertThatThrownBy(() -> service.quote("바이낸스코인"))
                .isInstanceOf(CryptoService.Unavailable.class);
    }

    @Test
    @DisplayName("없는 심볼만 미상장이다 — 418·451까지 묶으면 물러서면 될 것을 '없는 코인'이라 답하게 된다")
    void separatesInvalidSymbolFromOutage() {
        CryptoService invalidSymbol = new CryptoService(new RecordingApi(),
                // BinanceApi가 400을 좁은 타입으로 갈라 던진다 — 그게 계약이다
                explodingBinance(new BinanceClient.UnknownSymbol("없는 심볼",
                        new HttpClientErrorException(HttpStatus.BAD_REQUEST))),
                resolverOf("BNB"), FIXED_CLOCK);
        CryptoService blocked = new CryptoService(new RecordingApi(),
                explodingBinance(new HttpClientErrorException(HttpStatus.UNAVAILABLE_FOR_LEGAL_REASONS)),
                resolverOf("BNB"), FIXED_CLOCK);

        assertThat(invalidSymbol.quote("바이낸스코인"))
                .as("없는 심볼 — 업비트에도 바이낸스에도 없으니 '찾지 못했다'가 맞다")
                .isEmpty();
        assertThat(blocked.quote("바이낸스코인")).get()
                .extracting(quote -> quote.binance().state())
                .as("지역 차단은 장애다 — '없는 코인'이 아니라 '잠시 뒤 다시'다")
                .isEqualTo(CryptoQuote.Quote.State.FAILED);
    }

    @Test
    @DisplayName("업비트 마켓 목록이 죽으면 미상장이 아니라 조회 실패다 — 상장 여부를 '모르는' 것이다")
    void marksUpbitFailedWhenMarketListIsDown() {
        UpbitApi exploding = new RecordingApi() {
            @Override
            public List<UpbitMarket> krwMarkets() {
                throw new IllegalStateException("서킷브레이커 열림");
            }
        };

        CryptoQuote quote = cryptoService(exploding, Map.of("BTCUSDT", "63703.69"),
                resolverOf("BTC")).quote("비트코인").orElseThrow();

        assertThat(quote.upbit().state()).isEqualTo(CryptoQuote.Quote.State.FAILED);
        assertThat(quote.binance().price().value())
                .as("업비트가 죽어도 바이낸스 값은 그대로 나간다").isEqualByComparingTo("63703.69");
    }

    @Test
    @DisplayName("업비트 이름으로 찾은 코인이 바이낸스에 없으면 미상장이다 — 「조회 실패」라 하면 영영 다시 친다")
    void marksAnUpbitOnlyCoinAsNotListedOnBinance() {
        CryptoService service = new CryptoService(new RecordingApi(),
                explodingBinance(new BinanceClient.UnknownSymbol("없는 심볼",
                        new HttpClientErrorException(HttpStatus.BAD_REQUEST))),
                explodingResolver(), FIXED_CLOCK);

        assertThat(service.quote("비트코인캐시").orElseThrow().binance().state())
                .isEqualTo(CryptoQuote.Quote.State.NOT_LISTED);
    }

    @Test
    @DisplayName("배치에 미상장 심볼이 하나 끼어 400이 나도 나머지는 값이 나간다 — 하나씩 다시 묻는다")
    void requeriesOneByOneWhenABatchHasAnUnknownSymbol() {
        BinanceApi strict = new BinanceApi(RestClient.builder(),
                new io.saiden.economyhelper.crypto.adapter.out.binance.BinanceBanGate(null, java.time.Clock.systemUTC()),
                TestProperties.offline()) {
            @Override
            public List<BinancePrice> prices(List<String> symbols) {
                if (symbols.contains("BCHUSDT")) {
                    throw new BinanceClient.UnknownSymbol("Invalid symbol.",
                            new HttpClientErrorException(HttpStatus.BAD_REQUEST));
                }
                return symbols.stream()
                        .map(symbol -> new BinancePrice(symbol, Price.of(new BigDecimal("63703.69")).orElse(null), null))
                        .toList();
            }
        };
        CryptoService service = new CryptoService(new RecordingApi(), strict, noResolver(), FIXED_CLOCK);

        List<CryptoQuote> quotes = service.quotesOf(List.of("KRW-BTC", "KRW-BCH"));

        assertThat(quotes).extracting(quote -> quote.binance().state())
                .containsExactlyInAnyOrder(CryptoQuote.Quote.State.OK, CryptoQuote.Quote.State.NOT_LISTED);
    }

    @Test
    @DisplayName("낱개 재조회 중 418을 맞으면 남은 코인은 부르지 않는다 — 밴 중의 호출이 밴을 늘린다(ADR-0008)")
    void stopsRequeryingOnceBanned() throws Exception {
        java.util.concurrent.atomic.AtomicInteger http = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CountDownLatch second = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean banned = new java.util.concurrent.atomic.AtomicBoolean();
        BinanceApi gated = new BinanceApi(RestClient.builder(),
                new io.saiden.economyhelper.crypto.adapter.out.binance.BinanceBanGate(null, java.time.Clock.systemUTC()),
                TestProperties.offline()) {
            @Override
            public List<BinancePrice> prices(List<String> symbols) {
                if (symbols.size() > 1) {
                    throw new BinanceClient.UnknownSymbol("Invalid symbol.",
                            new HttpClientErrorException(HttpStatus.BAD_REQUEST));
                }
                // BinanceApi의 밴 문을 흉내 낸다 — 닫힌 뒤에는 HTTP가 안 나간다
                if (banned.get()) {
                    throw new BinanceClient.Banned(FIXED_CLOCK.instant().plusSeconds(120));
                }
                if (http.incrementAndGet() == 1) {
                    // 첫 낱개가 418을 받기 전에 다른 낱개가 문을 지나는지 본다. 차례로 묻는다면 아무도 안 온다
                    try {
                        second.await(300, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    banned.set(true);
                    throw new HttpClientErrorException(HttpStatus.I_AM_A_TEAPOT);
                }
                second.countDown();
                return List.of(new BinancePrice(symbols.getFirst(), Price.of(BigDecimal.ONE).orElse(null), null));
            }
        };
        CryptoService service = new CryptoService(new RecordingApi(), gated, noResolver(), FIXED_CLOCK);

        service.quotesOf(List.of("KRW-BTC", "KRW-ETH", "KRW-BCH"));

        assertThat(http).as("418 뒤로는 한 번도 부르지 않는다").hasValue(1);
    }

    @Test
    @DisplayName("업비트 이름이 하나로 맞았는데 시세가 죽으면 그 코인을 조회 실패로 적는다 — LLM으로 넘겨 다른 코인을 답하지 않는다")
    void keepsTheMatchedCoinWhenUpbitTickersFail() {
        RecordingApi deadTickers = new RecordingApi() {
            @Override
            public List<UpbitTicker> tickers(List<String> markets) {
                throw new IllegalStateException("업비트 시세 503");
            }
        };
        CryptoService service = cryptoService(deadTickers, Map.of(), resolverOf("ETH"));

        CryptoQuote quote = service.quote("비트코인캐시").orElseThrow();

        assertThat(quote.name()).isEqualTo("비트코인캐시");
        assertThat(quote.upbit().state()).isEqualTo(CryptoQuote.Quote.State.FAILED);
    }

    @Test
    @DisplayName("업비트 이름이 하나로 맞았는데 거래대금이 비어도 그 코인이다 — 고를 것이 없는데 LLM으로 넘기지 않는다")
    void keepsTheSingleMatchWithoutTradeVolume() {
        CryptoService service = cryptoService(new NoVolumeApi(), Map.of(), resolverOf("ETH"));

        CryptoQuote quote = service.quote("비트코인캐시").orElseThrow();

        assertThat(quote.market()).isEqualTo("KRW-BCH");
        assertThat(quote.upbit().price().value()).isEqualByComparingTo("700000");
    }

    @Test
    @DisplayName("후보가 여럿인데 거래대금이 다 비면 고르지 못했다고 던진다 — LLM에게 넘기면 다른 코인이 답이 된다")
    void refusesToPickWithoutTradeVolume() {
        CryptoService service = cryptoService(new NoVolumeApi(), Map.of(), explodingResolver());

        // 웹훅이 「잠시 후 다시」로 답한다 — 거래대금 없이 아무거나 고르면 틀린 코인이 나간다
        assertThatThrownBy(() -> service.quote("비트")).isInstanceOf(IllegalStateException.class);
    }

    /** 업비트가 시세는 주는데 24시간 거래대금을 비워 준 상태. */
    private static final class NoVolumeApi extends RecordingApi {
        @Override
        public List<UpbitTicker> tickers(List<String> markets) {
            return super.tickers(markets).stream()
                    .map(ticker -> new UpbitTicker(ticker.market(), ticker.tradePrice(), null,
                            ticker.change(), ticker.tradedAt()))
                    .toList();
        }
    }

    /** 업비트 마켓 목록이 죽은 상태 — 브레이커 열림·타임아웃을 대표한다. 시세(tickers)는 산다. */
    private static UpbitApi deadMarketList() {
        return new RecordingApi() {
            @Override
            public List<UpbitMarket> krwMarkets() {
                throw new IllegalStateException("서킷브레이커 열림");
            }
        };
    }

    /** 마켓 목록을 몇 번 읽는지 센다 — 캐시 판을 푸는 횟수가 곧 이것이다. */
    private static final class CountingApi extends RecordingApi {
        private final java.util.concurrent.atomic.AtomicInteger marketReads =
                new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public List<UpbitMarket> krwMarkets() {
            marketReads.incrementAndGet();
            return super.krwMarkets();
        }
    }

    /** 바이낸스가 아무것도 못 주는 상태. 기존 단언은 업비트만 보므로 이게 기본값이다. */
    private static CryptoService cryptoService(UpbitApi upbit) {
        return cryptoService(upbit, Map.of());
    }

    private static CryptoService cryptoService(UpbitApi upbit, Map<String, String> binancePrices) {
        return cryptoService(upbit, binancePrices, noResolver());
    }

    private static CryptoService cryptoService(UpbitApi upbit, Map<String, String> binancePrices,
                                               CryptoResolver resolver) {
        return new CryptoService(upbit, new BinanceApi(RestClient.builder(),
                new io.saiden.economyhelper.crypto.adapter.out.binance.BinanceBanGate(null, java.time.Clock.systemUTC()), TestProperties.offline()) {
            @Override
            public List<BinancePrice> prices(List<String> symbols) {
                return symbols.stream()
                        .filter(binancePrices::containsKey)
                        .map(symbol -> new BinancePrice(symbol, Price.of(new BigDecimal(binancePrices.get(symbol))).orElse(null), null))
                        .toList();
            }
        }, resolver, FIXED_CLOCK);
    }

    /** 바이낸스가 죽은 상태 — 지역 차단·타임아웃·브레이커 열림을 모두 대표한다. */
    private static CryptoService cryptoServiceWithDeadBinance(UpbitApi upbit) {
        return new CryptoService(upbit, explodingBinance(new IllegalStateException("451 지역 차단")),
                noResolver(), FIXED_CLOCK);
    }

    private static BinanceApi explodingBinance(RuntimeException failure) {
        return new BinanceApi(RestClient.builder(),
                new io.saiden.economyhelper.crypto.adapter.out.binance.BinanceBanGate(null, java.time.Clock.systemUTC()), TestProperties.offline()) {
            @Override
            public List<BinancePrice> prices(List<String> symbols) {
                throw failure;
            }
        };
    }

    /** LLM이 못 푼 상태 — 업비트 이름 매칭 경로를 고정한다. */
    private static CryptoResolver noResolver() {
        return new CryptoResolver(null, null) {
            @Override
            public Optional<ResolvedCoin> resolve(String query) {
                return Optional.empty();
            }
        };
    }

    /** 불리면 안 되는 상태 — 업비트가 푸는 검색어에 Gemini가 나가면 여기서 드러난다. */
    private static CryptoResolver explodingResolver() {
        return new CryptoResolver(null, null) {
            @Override
            public Optional<ResolvedCoin> resolve(String query) {
                throw new AssertionError("업비트가 푸는 검색어에 LLM을 불렀습니다: " + query);
            }
        };
    }

    /** LLM이 티커를 준 상태. 프롬프트·파싱은 이 클래스의 관심사가 아니다. */
    private static CryptoResolver resolverOf(String symbol) {
        return new CryptoResolver(null, null) {
            @Override
            public Optional<ResolvedCoin> resolve(String query) {
                return Optional.of(new ResolvedCoin(symbol));
            }
        };
    }

    @Test
    @DisplayName("목록 캐시에 남은 상장폐지 코인 하나가 묶음 시세 전체를 404로 죽이면 목록을 다시 읽고 한 번만 더 묻는다")
    void retriesOnceWithoutADelistedMarket() {
        // 실측(2026-12-08): /v1/ticker?markets=KRW-BTC,KRW-NOPEXX → 404 {"error":{"message":"Code not found"}} — 묶음 전체가 실패한다
        List<UpbitMarket> stale = new ArrayList<>(MARKETS);
        stale.add(UpbitMarket.of("KRW-GONE", "사라진코인", "Gone"));
        RecordingApi api = new RecordingApi() {
            private boolean forgotten;

            @Override
            public List<UpbitMarket> krwMarkets() {
                return forgotten ? MARKETS : stale;
            }

            @Override
            public void forgetMarkets() {
                forgotten = true;
            }

            @Override
            public List<UpbitTicker> tickers(List<String> markets) {
                if (markets.contains("KRW-GONE")) {
                    throw new UpbitClient.UnknownMarket("Code not found", null);
                }
                return super.tickers(markets);
            }
        };

        assertThat(cryptoService(api).quotesOf(List.of("KRW-BTC", "KRW-GONE")))
                .extracting(CryptoQuote::market).containsExactly("KRW-BTC");
    }

    @Test
    @DisplayName("새 목록에도 그 마켓이 그대로면 다시 묻지 않고 장애로 던진다 — 세지 않는 404를 되풀이하면 호출마다 목록을 다시 읽는다")
    void treatsA404ForAStillListedMarketAsAFailure() {
        RecordingApi api = new RecordingApi() {
            @Override
            public void forgetMarkets() {
            }

            @Override
            public List<UpbitTicker> tickers(List<String> markets) {
                if (!tickerCalls.isEmpty() || markets.isEmpty()) {
                    return super.tickers(markets);
                }
                throw new UpbitClient.UnknownMarket("Code not found", null);
            }
        };

        assertThat(cryptoService(api).quotesOf(List.of("KRW-BTC"))).as("브리핑은 그 칸을 비우고 나간다").isEmpty();
        assertThat(api.tickerCalls).as("새 목록에도 있으니 다시 묻지 않는다").isEmpty();
    }

    @Test
    @DisplayName("LLM이 찾은 코인도 낡은 목록을 다시 읽는다 — 안 그러면 목록 캐시(6시간)가 끝날 때까지 「조회 실패」다")
    void refreshesTheMarketListOnTheLlmPathToo() {
        AtomicInteger forgotten = new AtomicInteger();
        List<UpbitMarket> stale = new ArrayList<>(MARKETS);
        stale.add(UpbitMarket.of("KRW-GONE", "사라진코인", "Gone"));
        RecordingApi api = new RecordingApi() {
            @Override
            public List<UpbitMarket> krwMarkets() {
                return forgotten.get() > 0 ? MARKETS : stale;
            }

            @Override
            public void forgetMarkets() {
                forgotten.incrementAndGet();
            }

            @Override
            public List<UpbitTicker> tickers(List<String> markets) {
                if (markets.contains("KRW-GONE")) {
                    throw new UpbitClient.UnknownMarket("Code not found", null);
                }
                return super.tickers(markets);
            }
        };

        cryptoService(api, Map.of(), resolverOf("GONE")).quote("없어진 그 코인");

        assertThat(forgotten).hasValue(1);
    }

    /** HTTP 계약은 {@link io.saiden.economyhelper.crypto.adapter.out.upbit.UpbitApiTest}가 본다. 여기서는 해석 규칙만 본다. */
    private static class RecordingApi extends UpbitApi {
        final List<List<String>> tickerCalls = new ArrayList<>();

        RecordingApi() {
            super(RestClient.builder(), TestProperties.offline());
        }

        @Override
        public List<UpbitMarket> krwMarkets() {
            return MARKETS;
        }

        @Override
        public List<UpbitTicker> tickers(List<String> markets) {
            tickerCalls.add(markets);
            return markets.stream()
                    .filter(TICKERS::containsKey)
                    .map(market -> new UpbitTicker(
                            market, Price.of(TICKERS.get(market)[0]).orElse(null), TICKERS.get(market)[1],
                            null, Instant.ofEpochMilli(1_786_497_710_484L)))
                    .toList();
        }
    }
}
