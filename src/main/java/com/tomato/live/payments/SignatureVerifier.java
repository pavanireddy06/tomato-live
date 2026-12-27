package com.tomato.live.payments;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies "X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>".
 * Uses the raw request bytes (never re-serialised JSON), a constant-time compare and a timestamp window.
 */
public final class SignatureVerifier {
    public enum Result { OK, MALFORMED, STALE, MISMATCH }

    private SignatureVerifier() {}

    public static Result verify(String secret, String header, byte[] rawBody, long toleranceSeconds, long nowEpochSeconds) {
        if (header == null || header.isBlank()) return Result.MALFORMED;
        Long timestamp = null;
        java.util.List<String> signatures = new java.util.ArrayList<>();
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if (kv[0].equals("t")) {
                try {
                    timestamp = Long.parseLong(kv[1].trim());
                } catch (NumberFormatException e) {
                    return Result.MALFORMED;
                }
            } else if (kv[0].equals("v1")) {
                signatures.add(kv[1].trim().toLowerCase());
            }
        }
        if (timestamp == null || signatures.isEmpty()) return Result.MALFORMED;

        // Check the signature first so an attacker cannot probe the clock window without a valid signature.
        byte[] expected = sign(secret, timestamp, rawBody).getBytes(StandardCharsets.US_ASCII);
        boolean match = false;
        for (String candidate : signatures) {
            match |= MessageDigest.isEqual(expected, candidate.getBytes(StandardCharsets.US_ASCII));
        }
        if (!match) return Result.MISMATCH;
        if (Math.abs(nowEpochSeconds - timestamp) > toleranceSeconds) return Result.STALE;
        return Result.OK;
    }

    public static String sign(String secret, long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
