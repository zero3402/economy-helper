package io.saiden.economyhelper.stock.adapter.out.kis;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.saiden.economyhelper.infrastructure.kis.KisResponse;
import java.math.BigDecimal;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * {@link KisStockApi}가 읽는 응답 스키마 — 경로마다 응답 모양이 달라 <b>나눠 둔다</b>
 * (표와 실측은 {@link KisStockApi} javadoc).
 */
final class KisStockResponses {

    private KisStockResponses() {
    }

    /**
     * {@code output2}의 한 칸 — <b>세 시장의 종가 필드 이름이 다르다.</b>
     *
     * <p>국내 종목은 {@code stck_clpr}, 국내 지수는 {@code bstp_nmix_prpr}, 해외(환율·미국
     * 지수)는 {@code ovrs_nmix_prpr}다(실측 픽스처 셋이 그것을 못 박고 있다). 셋을 다 선언해
     * 두고 <b>온 것을 쓴다</b> — {@code @JsonIgnoreProperties}라 없는 필드는 그냥 {@code null}이
     * 되므로 한 타입이 셋을 덮는다. 시장마다 레코드를 두면 세 벌이 생기고 한쪽만 고쳐지는
     * 날이 온다({@code KisChartPrice}가 환율과 미국 지수를 한 스키마로 두는 것과 같은 판단이다).
     *
     * @param date 그 거래일 {@code yyyyMMdd}
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Bar(@JsonProperty("stck_bsop_date") String date,
               @JsonProperty("xymd") String overseasStockDate,
               @JsonProperty("stck_clpr") BigDecimal domesticStock,
               @JsonProperty("bstp_nmix_prpr") BigDecimal domesticIndex,
               @JsonProperty("ovrs_nmix_prpr") BigDecimal overseasIndex,
               @JsonProperty("clos") BigDecimal overseasStock) {

        /** 온 것 하나. 넷 다 없으면 {@code null}이고 그 칸은 걸러진다. */
        BigDecimal close() {
            if (domesticStock != null) {
                return domesticStock;
            }
            if (domesticIndex != null) {
                return domesticIndex;
            }
            return overseasIndex != null ? overseasIndex : overseasStock;
        }

        /**
         * 그 칸의 날짜. 경로마다 이름이 다르지만 <b>형식은 같다</b> —
         * 넷 다 {@code yyyyMMdd}다(실측 {@code xymd:"20260821"}).
         */
        String on() {
            return date != null ? date : overseasStockDate;
        }
    }

    /**
     * 일자별 배열만 필요한 응답 — 같은 응답의 {@code output1}(현재가)은 시세 경로가 제 캐시로
     * 든다. <b>수명이 달라 캐시를 나눴다</b>: 시세는 1분, 일봉은 12시간이다.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record DailyChart(@JsonProperty("rt_cd") String resultCode,
                      @JsonProperty("msg1") String message,
                      @JsonProperty("msg_cd") String messageCode,
                      @JsonProperty("output2") List<Bar> bars) implements KisResponse {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record DomesticStock(@JsonProperty("rt_cd") String resultCode,
                         @JsonProperty("msg1") String message,
                         @JsonProperty("msg_cd") String messageCode,
                         @JsonProperty("output1") Quote output,
                         @JsonProperty("output2") JsonNode bars) implements KisResponse {

        /**
         * @param name          {@code hts_kor_isnm} — 한글 종목명. <b>지수와 달리 제대로 온다</b>
         * @param price         {@code stck_prpr} — 현재가
         * @param changePercent {@code prdy_ctrt} — 전일 대비율(%)
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Quote(@JsonProperty("hts_kor_isnm") String name,
                     @JsonProperty("stck_prpr") BigDecimal price,
                     @JsonProperty("prdy_ctrt") BigDecimal changePercent) {}
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record DomesticIndex(@JsonProperty("rt_cd") String resultCode,
                         @JsonProperty("msg1") String message,
                         @JsonProperty("msg_cd") String messageCode,
                         @JsonProperty("output1") Quote output,
                         @JsonProperty("output2") JsonNode bars) implements KisResponse {

        /**
         * <b>필드 이름이 종목과 다르다.</b> 지수만 {@code bstp_nmix_} 접두가 붙는데, 특히
         * 등락률을 종목 이름({@code prdy_ctrt})으로 읽으면 조용히 {@code null}이 된다 —
         * 화면에서 등락률만 사라지고 값은 멀쩡해 알아채기 어렵다.
         *
         * <p>{@code hts_kor_isnm}은 담지 않는다. 코스피가 {@code "종합"}, 코스닥이
         * {@code "KOSDAQ"}으로 와서(실측) 어느 쪽도 화면에 쓸 수 없다 — 이름은 설정에서 온다.
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Quote(@JsonProperty("bstp_nmix_prpr") BigDecimal price,
                     @JsonProperty("bstp_nmix_prdy_ctrt") BigDecimal changePercent) {}
    }

    /**
     * 미국 종목 — <b>여기만 {@code output1}이 아니라 {@code output}이다.</b>
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record UsStock(@JsonProperty("rt_cd") String resultCode,
                   @JsonProperty("msg1") String message,
                   @JsonProperty("msg_cd") String messageCode,
                   @JsonProperty("output") Quote output) implements KisResponse {

        /**
         * @param price         {@code last} — 현재가(달러)
         * @param previousClose {@code base} — 전일 종가. <b>등락률을 이 둘로 낸다</b>
         */
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Quote(@JsonProperty("last") BigDecimal price,
                     @JsonProperty("base") BigDecimal previousClose) {}
    }
}
