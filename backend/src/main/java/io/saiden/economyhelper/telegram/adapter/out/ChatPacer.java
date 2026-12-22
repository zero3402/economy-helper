package io.saiden.economyhelper.telegram.adapter.out;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 같은 방에 연달아 보낼 때 <b>발송 시작 사이</b>의 최소 간격.
 *
 * <p>텔레그램은 같은 채팅방에 <b>초당 한 통</b>을 권고한다. 붙여 쏘면 429와
 * {@code retry_after}를 맞을 수 있는데, 간격을 지키는 편이 재시도에 기대는 것보다 단순하고 확실하다.
 *
 * <p>⚠️ <b>「통 사이에 1초를 잔다」가 아니다.</b> 그러면 앞 통의 HTTP(실측 764ms)와 <b>합산</b>돼
 * 브리핑 한 번이 (통 수 − 1) × 그 HTTP 시간만큼 더 잔다(통 수는 ADR-0015). 방마다 「마지막 발송
 * 시작 + 간격」을 기억해 <b>남은 만큼만</b> 기다리고, 부르는 쪽은 쉴 필요가 없다.
 *
 * <p>{@code KisThrottle}과 같은 모양(공평한 락 + {@code nextAllowed})이되 <b>방마다 하나</b>다 —
 * 권고가 방 단위라서다. 다른 방으로 가는 통은 서로 기다리지 않는다.
 */
final class ChatPacer {

    private final long intervalNanos;
    private final ConcurrentHashMap<String, ChatGate> gates = new ConcurrentHashMap<>();

    /** @param minInterval 0이면 간격을 두지 않는다(테스트) */
    ChatPacer(Duration minInterval) {
        this.intervalNanos = Math.max(0, minInterval.toNanos());
    }

    /** 그 방의 앞 통과 간격이 벌어질 때까지 기다린다 — 실제 HTTP 호출 직전에 부른다. */
    void pace(String chatId) {
        if (intervalNanos == 0) {
            return;
        }
        gate(chatId).pace(intervalNanos);
    }

    private ChatGate gate(String chatId) {
        return gates.computeIfAbsent(chatId == null ? "" : chatId, key -> new ChatGate());
    }

    /**
     * 429의 {@code retry_after}를 <b>그 방의 문에 건다</b> — 다시 보내는 통도, 그 사이 같은 방으로 가려던
     * 다른 통도 그 시각까지 기다리고, 다시 보낸 통이 새 「마지막 발송 시작」이 된다.
     *
     * <p>문을 거치지 않고 자고 나서 보내면 다시 보낸 통이 간격 장부에 안 남아, 바로 다음 통이
     * 그 뒤에 붙어 나가 429를 또 맞는다. 방이 없는 호출({@code getMe}·{@code getChat})이나 간격을
     * 끈 설정에서는 문이 없으므로 그냥 잔다.
     */
    void waitOut(String chatId, Duration retryAfter) {
        if (chatId == null || intervalNanos == 0) {
            sleep(retryAfter);
            return;
        }
        ChatGate gate = gate(chatId);
        gate.holdFor(retryAfter.toNanos());
        gate.pace(intervalNanos);
    }

    /**
     * 텔레그램이 「N초 뒤에」라고 한 것을 지킨다 — 인터럽트는 {@link ChatGate#pace}처럼 되살려 던진다.
     */
    private static void sleep(Duration wait) {
        try {
            Thread.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("텔레그램 429 대기 중 중단됐습니다");
        }
    }

    /**
     * 방 하나의 문. {@code synchronized}가 아닌 이유는 가상 스레드다 — 그 안에서 자면 캐리어가 핀 된다.
     * <b>HTTP 호출 동안 잡고 있지 않는다</b> — 간격만 지키면 되고, 같은 방의 다른 답을 줄 세울 이유는 없다.
     */
    private static final class ChatGate {
        private final ReentrantLock lock = new ReentrantLock(true);
        private long nextAllowed = System.nanoTime();

        void pace(long intervalNanos) {
            lock.lock();
            try {
                long waitNanos = nextAllowed - System.nanoTime();
                if (waitNanos > 0) {
                    Thread.sleep(Duration.ofNanos(waitNanos));
                }
                nextAllowed = System.nanoTime() + intervalNanos;
            } catch (InterruptedException e) {
                // 인터럽트는 삼키지 않고 플래그를 되살린다 — 종료 신호가 무시되면 컨테이너가 강제 종료된다.
                // ⚠️ 그리고 **던진다.** 정상 반환하면 종료 중 남은 통이 간격 없이 연달아 나가
                //    429를 우리가 만든다 — KisThrottle이 Congested를 던지는 것과 같은 자리다
                Thread.currentThread().interrupt();
                throw new IllegalStateException("텔레그램 발송 간격을 기다리다 중단됐습니다");
            } finally {
                lock.unlock();
            }
        }

        /** 지금부터 {@code waitNanos} 동안 이 방의 문을 닫는다 — 이미 더 늦게 열릴 예정이면 그대로 둔다. */
        void holdFor(long waitNanos) {
            lock.lock();
            try {
                long until = System.nanoTime() + waitNanos;
                // nanoTime은 뺄셈으로만 견준다 — 값 자체는 넘칠 수 있다
                if (until - nextAllowed > 0) {
                    nextAllowed = until;
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
