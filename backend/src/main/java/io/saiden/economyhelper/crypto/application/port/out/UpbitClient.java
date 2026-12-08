package io.saiden.economyhelper.crypto.application.port.out;

import io.saiden.economyhelper.crypto.domain.UpbitMarket;
import io.saiden.economyhelper.crypto.domain.UpbitTicker;
import io.saiden.economyhelper.shared.domain.DailyBar;
import java.util.List;

/**
 * 업비트 칸 — 원화 시세·마켓 목록·일봉.
 *
 * <p>바이낸스({@link BinanceClient})와 한 포트로 합치지 않는다. 화면이 두 거래소를 나란히 적고
 * 김치 프리미엄을 내므로 둘은 폴백 관계가 아니라 <b>각자의 칸</b>이다.
 * 실패는 삼키지 않고 던진다 — 알릴지는 호출자가 정한다.
 */
public interface UpbitClient {

    /** 원화 마켓 전체 목록. 이름 매칭({@link io.saiden.economyhelper.crypto.domain.UpbitMarketIndex})의 재료다. */
    List<UpbitMarket> krwMarkets();

    /**
     * 여러 마켓의 시세를 <b>한 번에</b>. 비어 있으면 호출하지 않는다.
     *
     * @throws UnknownMarket 묶음 안에 업비트가 모르는 마켓이 하나라도 있을 때 — 묶음 전체가 실패한다
     */
    List<UpbitTicker> tickers(List<String> markets);

    /** 마켓 목록 캐시를 버린다 — 상장폐지된 마켓이 캐시에 남아 시세 묶음을 죽였을 때. */
    void forgetMarkets();

    /** 차트용 일봉. 상장 직후 코인은 요청한 개수보다 적게 온다 — 실패가 아니다. */
    List<DailyBar> dailyBars(String market);

    /**
     * 업비트가 모르는 마켓이 묶음에 있다 — 2026-12-08 실측: {@code markets=KRW-BTC,KRW-NOPEXX} →
     * 404 {@code Code not found}로 <b>묶음 전체</b>가 실패한다. 거래소 장애가 아니라 우리 목록이 낡은 것이라
     * 브레이커에 세지 않는다.
     */
    class UnknownMarket extends RuntimeException {

        public UnknownMarket(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
