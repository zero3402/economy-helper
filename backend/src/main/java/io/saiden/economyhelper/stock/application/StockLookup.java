package io.saiden.economyhelper.stock.application;

import io.saiden.economyhelper.config.EconomyHelperProperties.UsSymbol;
import io.saiden.economyhelper.shared.support.FailureReason;
import io.saiden.economyhelper.shared.support.QueryNormalizer;
import io.saiden.economyhelper.stock.application.port.out.StockQueryResolver;
import io.saiden.economyhelper.stock.domain.Listing;
import io.saiden.economyhelper.stock.domain.ResolvedStock;
import io.saiden.economyhelper.stock.domain.StockQuote;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code /stock} 검색 <b>한 번</b> — 검색어와 그 정규화 형태, 그리고 그사이 만난 장애({@link Outages})를 함께 든다.
 *
 * <p>{@link StockService#answer}가 검색마다 새로 만든다. 종목코드 모양이 아닌 검색어가 여기로 온다 —
 * 해석기(LLM)에 묻고, 그 답과 원문으로 국내 색인·이름 검색·미국 티커를 차례로 시도한다. 시세·전망을 실제로
 * 가져오는 일은 {@link StockService}가 한다.
 */
final class StockLookup {

    /** 로그는 나누기 전처럼 {@link StockService} 이름으로 남긴다. */
    private static final Logger log = LoggerFactory.getLogger(StockService.class);

    private final StockService service;
    private final StockQueryResolver resolver;
    private final StockListings listings;

    /** 사용자가 친 원문. */
    private final String query;
    /** {@link QueryNormalizer#normalize}한 열쇠 — 해석기에 넘긴다. */
    private final String key;
    /** {@link QueryNormalizer#forLookup}이 만든 형태 — 코드·티커·색인이 같은 목록을 본다. */
    private final List<String> forms;
    /** 이번 검색이 만난 장애 — 전부 빈손일 때만 던진다. */
    private final Outages outages = new Outages();

    StockLookup(StockService service, StockQueryResolver resolver, StockListings listings,
                String query, String key, List<String> forms) {
        this.service = service;
        this.resolver = resolver;
        this.listings = listings;
        this.query = query;
        this.key = key;
        this.forms = forms;
    }

    /** 딱 맞는 이름 → 해석 → 미국·지수·국내 순으로 찾는다. 다 빈손이고 장애가 있었으면 {@link Unavailable}을 던진다. */
    Optional<Answer> run() {
        Optional<Answer> known = byKnownName();
        if (known.isPresent()) {
            return known;
        }
        Optional<ResolvedStock> resolved = resolve();
        // 해석기가 죽었거나 딱 맞는 이름의 시세가 장애였다 — 부분일치는 다른 종목일 수 있어 받지 않는다
        boolean exactOnly = outages.any();

        if (resolved.filter(ResolvedStock::isUs).isPresent()) {
            return usOrFallback(resolved.get());
        }
        if (resolved.filter(ResolvedStock::isIndex).isPresent()) {
            return indexOrFallback(resolved.get());
        }
        Optional<Answer> found = search(resolved, exactOnly);
        // ⚠️ 국내 이름 검색까지 다 빈손이다. 원문이 미국 티커 모양이면 한 번 더 —
        //    LLM이 죽거나 거절해도 사용자가 친 글자로 찾을 수 있어야 한다
        return outages.settle(found.isPresent() ? found : outages.attempt(() -> usByTicker(null)));
    }

    /**
     * 지수나 국내 상장의 이름을 <b>그대로</b> 쳤으면 LLM을 기다리지 않는다 — 메모리의 색인이 이미 답을 안다.
     *
     * <p>⚠️ 한글이 든 이름만 상장과 견준다. 영문 상장명은 미국 티커와 겹칠 수 있다.
     */
    private Optional<Answer> byKnownName() {
        if (key.contains("etf")) {
            // forms는 etf도 군더더기로 뗀다 — 「코스피 etf」가 지수로 나가지 않게 LLM이 ETF를 고른다
            return Optional.empty();
        }
        Optional<Answer> index = byIndexName();
        List<String> korean = forms.stream().filter(QueryNormalizer::hasHangul).toList();
        if (index.isPresent() || korean.isEmpty()) {
            return index;
        }
        return outages.attempt(() -> byExactListing(korean.getFirst(), korean));
    }

    /** 원문이 설정에 박힌 국내 지수 이름일 때. */
    private Optional<Answer> byIndexName() {
        return forms.stream()
                .filter(service::knowsIndex)
                .findFirst()
                .flatMap(form -> outages.attempt(() -> service.indexAnswer(form)));
    }

    /** 해석이 미국 종목일 때 — 그 티커로 묻고, 빈손이면 원문 티커 → 이름이 딱 맞는 국내 상장 순으로 내려간다. */
    private Optional<Answer> usOrFallback(ResolvedStock us) {
        Optional<Answer> found = outages.attempt(() -> service.usAnswer(us));
        if (found.isPresent()) {
            return found;
        }
        // LLM이 US라고는 했는데 티커를 못 냈거나 그 티커가 시세에 없다.
        // 국내가 코드 → 이름 → 원문으로 세 번 시도하는 것과 같은 자리다.
        // ⚠️ 국내 상장을 US로 잘못 읽었을 수도 있다 — 이름이 딱 맞는 국내 상장만 받는다
        return outages.settle(outages.attempt(() -> usByTicker(us.code()))
                .or(() -> outages.attempt(() -> byExactListing(us.name(), forms))));
    }

    /**
     * 해석이 국내 지수일 때 — 조회가 통째로 다르다(종목코드가 없고 시가총액도 없다).
     *
     * <p>업종코드는 비워 보낸다. 설정에 있는 지수면 KIS가 제 표에서 채우고, 없으면 이름으로 찾는 2순위가 맡는다 —
     * LLM에게 지수코드를 지어내게 두지 않는다. 목표주가는 없다(낼 주체가 없다). 차트는 붙는다 — 열쇠가 그 이름이다.
     */
    private Optional<Answer> indexOrFallback(ResolvedStock index) {
        // ⚠️ 이름 없는 지수 해석은 조회할 열쇠가 없다. 그대로 넘기면 KIS 표 조회가 null 키로
        //    NPE를 kisStock 브레이커 안에서 던져 HTTP 없이 실패가 쌓인다(Unsupported가 막으려던 모양)
        String name = index.name();
        Optional<Answer> byIndex = index.hasName()
                ? outages.attempt(() -> service.indexAnswer(name))
                : Optional.empty();
        // ⚠️ 여기서 무조건 돌려주면 한 방향 문이 된다 — LLM이 ETF를 INDEX로 잘못 읽으면(「코덱스 코스피」)
        //    국내 지수 조회가 빈손인 채로 끝난다. 다만 부분일치로는 받지 않는다: 지수 장애 중에
        //    「코스피」가 「KODEX 코스피」 ETF로 바뀌어 나가면 틀린 값이다
        return outages.settle(byIndex
                .or(() -> outages.attempt(() -> byExactListing(name, forms)))
                .or(() -> outages.attempt(() -> usByTicker(null))));
    }

    /**
     * 한 번의 {@link StockService#answer}가 만난 장애 — <b>다른 길을 다 해 본 뒤에야</b> 알린다.
     *
     * <p>코드로 묻다 장애가 났어도 이름 검색(공공데이터포털)이 답할 수 있다. 그래서 장애를 만나면
     * 기억만 하고 다음 길로 가고, <b>전부 빈손일 때만</b> 던진다 — 그때는 「못 찾음」이라 단정할 수 없다.
     */
    private static final class Outages {

        private Unavailable first;

        Optional<Answer> attempt(Supplier<Optional<Answer>> lookup) {
            try {
                return lookup.get();
            } catch (Unavailable e) {
                if (first == null) {
                    first = e;
                }
                return Optional.empty();
            }
        }

        /** 다른 길을 거치지 않고 생긴 장애를 기억한다 — 해석기 고장이 그것이다. */
        void note(Unavailable outage) {
            if (first == null) {
                first = outage;
            }
        }

        boolean any() {
            return first != null;
        }

        Optional<Answer> settle(Optional<Answer> found) {
            if (found.isEmpty() && first != null) {
                throw first;
            }
            return found;
        }
    }

    /**
     * 검색어 해석 — <b>고장은 빈손이 아니라 장애로 기억한다.</b>
     *
     * <p>해석기가 죽었어도({@code LlmJson.Failed}, 거기 걸린 {@code @Cacheable} 프록시의 Redis 예외까지)
     * {@code /stock} 전체를 버리지 않고 원문으로 찾는다 — 「삼성전자」는 LLM 없이도 걸린다. 다만 그 사실을
     * {@code outages}에 남긴다: 원문으로도 못 찾으면 「못 찾음」이 아니라 「잠시 후 다시」다 — 살아 있는 해석기라면
     * 「네이버」를 NAVER로 옮겼다(실물 감사 2026-10-14).
     */
    private Optional<ResolvedStock> resolve() {
        try {
            return resolver.resolve(key);
        } catch (RuntimeException e) {
            log.warn("[stock] '{}' 해석 실패 — 딱 맞는 이름만 원문으로 찾습니다: {}", key, FailureReason.of(e));
            outages.note(new Unavailable("종목 해석 '" + key + "'", e));
            return Optional.empty();
        }
    }

    /**
     * LLM이 판단한 종목코드 → 정식명 → 원문 순으로 시도한다.
     *
     * <p><b>LLM의 답을 그대로 믿지 않는다.</b> 코드도 이름도 실제 시세에서 다시 찾고,
     * 걸리지 않으면 버린다 — 지어낸 종목코드는 조회 결과가 비어 자연히 걸러진다.
     *
     * <p>⚠️ <b>존재하는 틀린 코드</b>는 그 그물에 안 걸린다. ETF는 이름이 비슷한 코드가 수십 개라
     * LLM이 {@code KODEX 미국나스닥100}의 코드에 {@code TIME 미국나스닥100액티브}라는 이름을 붙여
     * 올 수 있고, 그러면 KIS가 멀쩡히 답해 <b>다른 ETF가 나간다</b>. 그래서 코드와 이름이 색인에서
     * <b>서로 다른 종목을 가리키면 이름을 먼저 믿는다.</b> 다만 이름으로도 못 찾으면 그때 코드를
     * 쓴다 — {@code 네이버}는 상장명이 {@code NAVER}라 이름 경로가 전부 빈손이고, 그 자리를 메우는
     * 것이 LLM의 코드다.
     *
     * <p>이름 경로는 둘이다. 색인({@link StockListings})이 먼저 — 코드를 주므로 1순위 시세와 전망·
     * 차트가 붙는다. 없으면 공공데이터포털(전일 종가, 코드 없음).
     *
     * <p>마지막에 원문으로 한 번 더 시도하는 것이 <b>LLM 장애에 대한 폴백</b>이다.
     * {@code 삼성전자}처럼 상장명을 그대로 친 경우는 LLM 없이도 걸린다 —
     * Gemini가 죽었다고 {@code /stock} 전체가 멈추면 안 된다. {@code 타임나스닥100}은 LLM 없이는
     * 빈손이다({@code 타임} ≠ {@code TIME}) — 그 소리를 맞추는 것이 LLM의 몫이다.
     *
     * <p>⚠️ <b>해석기가 죽었거나 딱 맞는 이름의 시세가 장애면({@code exactOnly}) 원문은 이름이 딱 맞을 때만 받는다.</b> 부분일치는 시총
     * 1위를 집어 오는데, LLM 없이는 그것이 물은 종목인지 가릴 길이 없다 — 「애플」이 {@code PLUS 애플채권혼합}
     * ETF로 나갔다(실물 감사 2026-10-14, Gemini 타임아웃 중). 틀린 값보다 「잠시 후 다시」가 낫다.
     * 해석기가 살아서 「특정하지 못했다」고 한 것은 다르다 — 그때는 지금까지처럼 부분일치도 받는다.
     */
    private Optional<Answer> search(Optional<ResolvedStock> resolved, boolean exactOnly) {
        if (resolved.isPresent()) {
            Optional<Answer> byResolved = byResolved(resolved.get());
            if (byResolved.isPresent()) {
                return byResolved;
            }
        }
        // LLM이 죽었거나 특정하지 못했다
        return byRawQuery(exactOnly);
    }

    /** LLM의 해석으로 찾는다 — 코드와 이름 중 무엇을 먼저 믿을지는 둘이 색인에서 맞는지({@link CodeTrust})가 정한다. */
    private Optional<Answer> byResolved(ResolvedStock found) {
        CodeTrust trust = codeTrust(found);
        boolean codeFirst = trust == CodeTrust.AGREES;
        if (codeFirst && found.hasCode()) {
            Optional<Answer> byCode = outages.attempt(() -> service.stockAnswer(found.code()));
            if (byCode.isPresent()) {
                return byCode;
            }
            log.info("[stock] LLM이 준 코드 {}가 시세에 없습니다 — 이름으로 다시 찾습니다", found.code());
        }
        if (found.hasName()) {
            // ⚠️ 코드가 **일반 종목**을 가리키는데 이름과 어긋나면, 이름은 딱 맞을 때만 이긴다 —
            //    부분일치는 형제 회사를 집는다(「포스코」+005490 → 이름에 포스코가 든 시총 1위 포스코퓨처엠).
            //    이름을 먼저 믿는 규칙은 ETF의 것이다: 이름이 비슷한 코드가 수십 개라 존재하는 틀린 코드가 흔하다
            Optional<Answer> byName = trust == CodeTrust.DISAGREES_WITH_STOCK
                    ? outages.attempt(() -> byExactListing(found.name(), List.of()))
                    : outages.attempt(() -> byListing(found.name()))
                            .or(() -> outages.attempt(() -> service.byName(found.name()).map(Answer::of)));
            if (byName.isPresent()) {
                return byName;
            }
        }
        if (!codeFirst) {
            // 이름으로는 못 찾았다 — 상장명이 영문인 종목(NAVER·POSCO홀딩스)이 여기다. 코드를 믿는다
            Optional<Answer> byCode = outages.attempt(() -> service.stockAnswer(found.code()));
            if (byCode.isPresent()) {
                return byCode;
            }
        }
        return Optional.empty();
    }

    /** 원문으로 찾는다 — 장애를 만났으면({@code exactOnly}) 이름이 딱 맞는 것만 받는다. */
    private Optional<Answer> byRawQuery(boolean exactOnly) {
        // ⚠️ 설정에 박힌 지수 이름이면 지수다 — 색인 부분일치로 가면 「코스피」가 「KODEX 코스피」 ETF가 된다
        Optional<Answer> asIndex = byIndexName();
        if (asIndex.isPresent()) {
            return asIndex;
        }
        if (exactOnly) {
            // 장애를 만났다 — 색인도 공공데이터포털도 이름이 딱 맞는 것만 받는다
            return outages.attempt(() -> byExactListing(query.strip(), forms))
                    .or(() -> outages.attempt(() -> byNames(true)));
        }
        // 원문이 그대로 종목명일 수 있다 — 군더더기를 뗀 형태까지 색인에 대 본다(「타임나스닥100 etf」의 etf)
        for (String form : forms) {
            Optional<Answer> byListing = outages.attempt(() -> byListing(form));
            if (byListing.isPresent()) {
                return byListing;
            }
        }
        return outages.attempt(() -> byNames(false));
    }

    /** LLM이 준 코드를 이름과 견준 결과. */
    private enum CodeTrust {
        /** 같은 종목이거나 견줄 수 없다(둘 중 하나가 없다·색인이 코드를 모른다·색인을 못 읽었다) — 코드가 먼저다. */
        AGREES,
        /** 코드가 ETF·ETN을 가리키는데 이름과 어긋난다 — 이름을 먼저 믿는다(부분일치도 받는다). */
        DISAGREES_WITH_FUND,
        /** 코드가 일반 종목을 가리키는데 이름과 어긋난다 — 이름은 딱 맞을 때만 이긴다. */
        DISAGREES_WITH_STOCK
    }

    /**
     * LLM이 준 코드와 이름이 <b>같은 종목</b>인가. 둘 중 하나가 없거나, 색인이 그 코드를 모르거나,
     * 색인을 못 받았으면 같다고 본다 — 그때는 지금까지처럼 코드가 먼저다(실재는 KIS가 확정한다).
     */
    private CodeTrust codeTrust(ResolvedStock found) {
        if (!found.hasCode() || !found.hasName()) {
            return CodeTrust.AGREES;
        }
        try {
            Optional<Listing> listed = listings.byCode(found.code());
            if (listed.isEmpty() || listings.sameListing(listed.get(), found.name())) {
                return CodeTrust.AGREES;
            }
            log.info("[stock] LLM이 준 코드 {}({})와 이름 '{}'이 다른 종목을 가리켜 이름을 먼저 봅니다",
                    found.code(), listed.get().name(), found.name());
            return listed.get().fund() ? CodeTrust.DISAGREES_WITH_FUND : CodeTrust.DISAGREES_WITH_STOCK;
        } catch (RuntimeException e) {
            log.warn("[stock] 종목 색인을 못 읽어 코드·이름 대조를 건너뜁니다: {}", FailureReason.of(e));
            return CodeTrust.AGREES;
        }
    }

    /**
     * 이름이 <b>딱 맞는</b> 국내 상장 — 부분일치를 받으면 틀린 값이 나가는 자리가 쓴다(해석이 지수·미국으로
     * 잘못 갔을 때, 코드가 일반 종목을 가리키는데 이름이 어긋날 때). 색인 실패는 장애다 — 빈손으로 삼키면
     * 다른 길까지 빈손일 때 「못 찾음」이 된다({@link Outages}가 다른 길을 다 해 본 뒤에 알린다).
     */
    private Optional<Answer> byExactListing(String name, List<String> forms) {
        try {
            return Stream.concat(Stream.ofNullable(name), forms.stream())
                    .map(listings::exact)
                    .flatMap(Optional::stream)
                    .findFirst()
                    .flatMap(listing -> service.stockAnswer(listing.code(), listing.fund()));
        } catch (Unavailable e) {
            // 색인은 찾았고 시세 출처가 장애다 — 「색인 실패」로 삼키면 「못 찾음」이 된다
            throw e;
        } catch (RuntimeException e) {
            log.warn("[stock] '{}' 색인 검색 실패: {}", name, FailureReason.of(e));
            throw new Unavailable("종목 색인 '" + name + "'", e);
        }
    }

    /**
     * 공공데이터포털 이름 검색 — <b>사용자가 친 표기 그대로</b> 먼저, 그다음 군더더기를 뗀 형태.
     *
     * <p>⚠️ 정규화한 형태만 보내면 늘 빈손이다 — 상장명이 대소문자·띄어쓰기를 지키는데({@code SK하이닉스}·
     * {@code TIGER 미국나스닥100}) 정규화는 소문자로 내리고 공백을 지운다. 조회는 1시간 캐시라 되풀이 비용이 작다.
     *
     * @param exact 참이면 상장명이 물은 이름과 <b>딱 맞는</b> 답만 받는다 — 이 검색은 부분일치({@code likeItmsNm})라
     *              시총 1위가 다른 종목일 수 있다({@link #search}의 {@code exactOnly})
     */
    private Optional<Answer> byNames(boolean exact) {
        // 한 형태의 실패로 나머지 형태를 버리지 않는다 — 장애는 기억했다가 전부 빈손일 때만 던진다
        //    이 검색 안에서만 쓰는 장애 기록이다 — 이번 검색 전체의 것({@code outages} 필드)과 따로 둔다
        Outages perForm = new Outages();
        Optional<Answer> found = Stream.concat(Stream.of(query.strip()), forms.stream())
                .distinct()
                .map(name -> perForm.attempt(() -> service.byName(name)
                        .filter(quote -> !exact || sameName(quote, name))
                        .map(Answer::of)))
                .flatMap(Optional::stream)
                .findFirst();
        return perForm.settle(found);
    }

    /** 시세의 이름이 물은 이름과 정규화해서 같은가 — {@code StockListings.exact}와 같은 잣대다. */
    private static boolean sameName(StockQuote quote, String asked) {
        String wanted = QueryNormalizer.normalize(asked);
        return !wanted.isEmpty() && quote.name() != null && wanted.equals(QueryNormalizer.normalize(quote.name()));
    }

    /**
     * 색인에서 이름으로 코드를 찾아 <b>1순위 경로</b>로 조회한다 — 실시간 시세에 전망·차트까지 붙는다.
     * 색인 실패는 장애로 던진다 — {@link Outages}가 기억하고 다음 수(공공데이터포털)로 넘어간다.
     */
    private Optional<Answer> byListing(String name) {
        try {
            return listings.find(name).flatMap(listing -> service.stockAnswer(listing.code(), listing.fund()));
        } catch (Unavailable e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("[stock] '{}' 색인 검색 실패 — 공공데이터포털로 넘어갑니다: {}", name, FailureReason.of(e));
            throw new Unavailable("종목 색인 '" + name + "'", e);
        }
    }

    /**
     * <b>원문을 미국 티커로 한 번 더</b> — LLM 장애·거절에 대한 폴백이다.
     *
     * <p>국내는 기회가 셋인데({@code search}: 코드 → 이름 → 원문) 미국은 {@code usQuote}가
     * {@code code}가 없으면 그 자리에서 포기한다. 이것이 없으면 LLM이 티커를 안 내놓을 때
     * 사용자가 <b>티커를 정확히 쳐도</b> {@code /stock JEPI}가 빈손이다.
     *
     * <p>지어내는 것이 아니다. 조회하는 것은 <b>사용자가 친 글자 그대로</b>이고 실재는 KIS가
     * 확정한다 — 없는 티커는 빈 문자열로 와서 자연히 걸러진다({@code KisUsQuotes.usStock}).
     * 이름은 티커를 그대로 쓴다: 티커를 친 사람에게 돌려줄 이름이 그것뿐이다.
     *
     * <p>{@code QueryNormalizer}가 검색어를 소문자로 내리므로 <b>여기서 대문자로 올린다.</b>
     *
     * @param already 해석기가 이미 준 심볼 — 같으면 다시 묻지 않는다. 없으면 {@code null}
     */
    private Optional<Answer> usByTicker(String already) {
        Optional<String> ticker = StockService.classShare(query).or(() -> tickerShaped(forms));
        if (ticker.isEmpty()) {
            return Optional.empty();
        }
        String symbol = ticker.get();
        // ⚠️ 해석기가 이미 이 심볼을 줬으면 그 조회가 방금 실패한 것이다 — 똑같은 것을 다시
        //    물어도 결과가 같고, 거래소 셋을 한 번 더 훑어 간격 문에서 3초를 더 쓴다
        if (symbol.equals(StockService.classShare(already).orElse(already))) {
            return Optional.empty();
        }
        log.info("[stock] '{}'를 미국 티커로 한 번 더 찾습니다", symbol);
        return service.usAnswer(new UsSymbol(symbol, symbol));
    }

    /**
     * 검색어에서 <b>미국 티커 모양</b>을 꺼낸다.
     *
     * <p>⚠️ <b>{@link QueryNormalizer#forLookup}을 탄다 — 원문을 그대로 보면 안 된다</b>
     * ({@link StockService#directCode}와 같은 규칙). 원문에 정규식을 걸면 {@code /stock JEPI 주가}·
     * {@code /stock JEPI?}에서 폴백이 통째로 꺼진다.
     *
     * <p>{@code forLookup}은 소문자로 내리고 군더더기를 뗀 후보를 준다. 티커는 대문자여야
     * 하므로 여기서 올린다.
     */
    private static Optional<String> tickerShaped(List<String> forms) {
        return forms.stream()
                .filter(StockLookup::looksLikeUsTicker)
                .findFirst()
                .map(candidate -> candidate.toUpperCase(Locale.ROOT));
    }

    /**
     * 미국 티커 <b>모양</b>. 영문 1~5자면 사용자가 티커를 직접 쳤을 수 있다.
     *
     * <p>⚠️ <b>이것은 「티커다」가 아니라 「티커일 수 있다」다.</b> 실재는 KIS가 확정한다 —
     * {@link Listing#codeShaped}가 「첫 자가 숫자인 영숫자 여섯」을 그렇게 쓰는 것과 같은 자리다. 다만 그쪽은 확실해서
     * 바로 조회하고, 이쪽은 <b>다른 길이 다 막힌 뒤 마지막에</b> 쓴다: {@code KO}·{@code SO}처럼
     * 국내 종목명일 수도 있는 짧은 영문이 있어서, 앞세우면 이름 검색을 가로챈다.
     */
    private static boolean looksLikeUsTicker(String candidate) {
        return !candidate.isEmpty() && candidate.length() <= 5
                && candidate.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'));
    }
}
