package io.saiden.economyhelper.shared.support;

import java.io.IOException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * 외부 호출 실패의 원인을 <b>메시지 없이</b> 옮긴 사본 — 타입과 상태 코드만 남긴다.
 *
 * <p>⚠️ 키를 URL에 싣는 출처(기상청·AccuWeather·수출입은행)가 쓴다. {@code ResourceAccessException}의
 * 메시지에는 요청 URL이, 4xx·5xx 메시지에는 상대가 보낸 본문이 들어가므로 원본을 원인으로 달지 않는다.
 * {@link FailureReason}이 읽는 것(상태 코드·{@code IOException}의 타입)은 그대로 남는다.
 */
public final class KeylessCause {

    private KeylessCause() {
    }

    /** @return 옮길 것이 없으면 {@code null} */
    public static RuntimeException of(RuntimeException e) {
        if (e instanceof RestClientResponseException response) {
            return new RestClientResponseException("HTTP " + response.getStatusCode().value(),
                    response.getStatusCode(), response.getStatusText(), null, null, null);
        }
        IOException io = ioCauseOf(e);
        if (e instanceof ResourceAccessException) {
            return new ResourceAccessException("I/O 실패", io);
        }
        return io == null ? null : new RestClientException("본문 읽기 실패", io);
    }

    /** 사슬에서 처음 만나는 {@code IOException} — JDK 클라이언트의 것이라 URL을 싣지 않는다. */
    private static IOException ioCauseOf(Throwable e) {
        for (Throwable cause = e.getCause(); cause != null && cause != e; cause = cause.getCause()) {
            if (cause instanceof IOException io) {
                return io;
            }
        }
        return null;
    }
}
