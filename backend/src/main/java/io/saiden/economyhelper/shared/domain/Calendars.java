package io.saiden.economyhelper.shared.domain;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;

/**
 * 시장의 달력 — 시간대와 벤더가 쓰는 날짜 모양을 <b>한 곳에</b> 둔다.
 *
 * <p>같은 {@code ZoneId.of("Asia/Seoul")}이 열 곳 넘게 따로 선언돼 있었다. 하나를 고치면 나머지가 남는다.
 */
public final class Calendars {

    /** 국내 시장·우리 사용자의 달력. */
    public static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    /** 미국 시장의 달력. */
    public static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    /**
     * {@code 20260812} — KIS·공공데이터포털·수출입은행·기상청이 쓰는 모양. <b>STRICT</b>라 {@code 20260231}을
     * 2월 28일로 옮기지 않고 거절한다({@code docs/design.md} 4.8).
     */
    public static final DateTimeFormatter COMPACT_DATE = DateTimeFormatter.ofPattern("uuuuMMdd")
            .withResolverStyle(ResolverStyle.STRICT);

    private Calendars() {
    }
}
