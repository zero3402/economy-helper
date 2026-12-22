package io.saiden.economyhelper.shared.support;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 글의 지문 — 캐시 키에 넣어 글이 바뀌면 키도 바뀌게 한다. */
public final class Fingerprint {

    private Fingerprint() {
    }

    /** SHA-256의 앞 {@code bytes}바이트를 16진수로({@code 2 × bytes}자). */
    public static String of(String text, int bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 지원하지 않는 JVM입니다", e);
        }
    }
}
