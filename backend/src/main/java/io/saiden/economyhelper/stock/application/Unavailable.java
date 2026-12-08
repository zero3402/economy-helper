package io.saiden.economyhelper.stock.application;

import io.saiden.economyhelper.shared.support.FailureReason;
import io.saiden.economyhelper.shared.support.Outage;

/**
 * <b>출처가 전부 장애로 실패했다</b> — 「그런 종목이 없다」가 아니다.
 *
 * <p>{@link StockService#answer}만 던진다. 웹훅이 이것을 받아 「잠시 후 다시」로 답한다(stock/AGENTS.md).
 * 브리핑 경로({@link StockService#answersOf}·{@link StockService#indicesOf}·{@link StockService#usAnswersOf})는
 * 던지지 않는다 — 종목마다 따로 실패하고 그 줄만 빠진다.
 */
public final class Unavailable extends Outage {

    public Unavailable(String what, RuntimeException cause) {
        super(what + "를 어느 출처에서도 가져오지 못했습니다 (장애): " + FailureReason.of(cause), cause);
    }
}
