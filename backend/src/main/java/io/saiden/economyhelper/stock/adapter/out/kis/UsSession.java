package io.saiden.economyhelper.stock.adapter.out.kis;

import static io.saiden.economyhelper.shared.domain.Calendars.NEW_YORK;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;

/**
 * 뉴욕 정규장 달력 — 월~금 09:30 ≤ t < 16:00(미국 동부, 서머타임은 시간대가 안다).
 *
 * <p><b>왜 필요한가.</b> 미국 종목 시세({@code price-detail})에는 날짜 필드가 없다(실측 2026-08-18 —
 * {@code last}·{@code base}뿐). 국내·지수는 일봉 날짜로 「오늘 값인가」를 가르는데({@code KisHeaders.closedBefore})
 * 종목은 그 단서가 없어, 주말·개장 전에 현재가 자리에 와 있는 전 거래일 종가에 읽은 시각을 찍고 실시간이라 했다.
 * 그래서 종목은 <b>장중인가만 이 달력으로</b> 가르고, 종가일은 일봉이 확인한 날짜를 쓴다({@code KisUsQuotes.usStockQuote}).
 *
 * <p><b>휴장일 표를 두지 않는다.</b> 이 달력은 「정규장 시각인가」만 답하고, 그날 장이 실제로 열렸는지는 일봉이 답한다 —
 * 정규장 시각에 오늘 봉이 없으면 평일 휴장일이고 전 거래일 종가로 나간다({@code KisUsQuotes.usStockQuote}). 표가 틀리거나
 * 묵으면 열린 장을 종가로 꾸미므로 출처가 확인한 거래일만 쓴다. 정규장 밖에는 {@code last}를 쓰지 않는다 — 주간거래
 * (실측 2026-12-09)·시간외 체결일 수 있다.
 */
final class UsSession {

    private static final LocalTime OPEN = LocalTime.of(9, 30);
    private static final LocalTime CLOSE = LocalTime.of(16, 0);

    private UsSession() {
    }

    /** 지금이 정규장 안인가. */
    static boolean isOpen(Instant now) {
        ZonedDateTime local = now.atZone(NEW_YORK);
        LocalTime time = local.toLocalTime();
        return isWeekday(local.getDayOfWeek()) && !time.isBefore(OPEN) && time.isBefore(CLOSE);
    }

    /**
     * 이 뉴욕 날짜의 정규장이 <b>지금 이미 끝났는가</b> — 끝난 날의 봉만 종가다.
     *
     * <p>⚠️ KIS 일봉에는 <b>아직 오지 않은 뉴욕 날짜의 봉</b>이 온다 — 한국 낮의 미국 주간거래 체결이 다음 거래일 봉으로
     * 잡힌다(실측 2026-12-09 11:27 KST = 뉴욕 12/08 21:27: 맨 위 행 {@code 20261209}, {@code last}가 움직였다).
     */
    static boolean settled(LocalDate day, Instant now) {
        ZonedDateTime local = now.atZone(NEW_YORK);
        LocalDate today = local.toLocalDate();
        return day.isBefore(today) || day.isEqual(today) && !local.toLocalTime().isBefore(CLOSE);
    }

    /** 정규장이 끝난 가장 최근 평일 — <b>판정에만 쓴다.</b> 휴장일일 수 있어 종가일로 적으면 안 된다. */
    static LocalDate lastSettledWeekday(Instant now) {
        LocalDate day = now.atZone(NEW_YORK).toLocalDate();
        while (!isWeekday(day.getDayOfWeek()) || !settled(day, now)) {
            day = day.minusDays(1);
        }
        return day;
    }

    /** 차트에 둘 봉인가 — 끝난 날, 그리고 정규장 안이면 오늘 진행 중인 봉(오른쪽 끝이 「지금」이다). */
    static boolean charted(LocalDate day, Instant now) {
        return settled(day, now) || isOpen(now) && day.isEqual(now.atZone(NEW_YORK).toLocalDate());
    }

    private static boolean isWeekday(DayOfWeek day) {
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
    }
}
