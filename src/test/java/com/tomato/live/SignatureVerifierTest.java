package com.tomato.live;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tomato.live.payments.SignatureVerifier;
import com.tomato.live.payments.SignatureVerifier.Result;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SignatureVerifierTest {
    private static final String SECRET = "whsec_aiopen_r2_test";
    private final byte[] body = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\"}".getBytes(StandardCharsets.UTF_8);
    private final long now = 1_800_000_000L;

    private String header(long t, byte[] b) {
        return "t=" + t + ",v1=" + SignatureVerifier.sign(SECRET, t, b);
    }

    @Test
    void validSignatureIsAccepted() {
        assertEquals(Result.OK, SignatureVerifier.verify(SECRET, header(now, body), body, 300, now));
    }

    @Test
    void forgedSignatureIsRejected() {
        String forged = "t=" + now + ",v1=" + "0".repeat(64);
        assertEquals(Result.MISMATCH, SignatureVerifier.verify(SECRET, forged, body, 300, now));
    }

    @Test
    void wrongSecretIsRejected() {
        String h = "t=" + now + ",v1=" + SignatureVerifier.sign("other-secret", now, body);
        assertEquals(Result.MISMATCH, SignatureVerifier.verify(SECRET, h, body, 300, now));
    }

    @Test
    void tamperedBodyIsRejected() {
        byte[] other = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"x\":1}".getBytes(StandardCharsets.UTF_8);
        assertEquals(Result.MISMATCH, SignatureVerifier.verify(SECRET, header(now, body), other, 300, now));
    }

    @Test
    void oldTimestampIsRejectedAsReplay() {
        assertEquals(Result.STALE, SignatureVerifier.verify(SECRET, header(now - 3600, body), body, 300, now));
    }

    @Test
    void malformedHeadersAreRejected() {
        assertEquals(Result.MALFORMED, SignatureVerifier.verify(SECRET, null, body, 300, now));
        assertEquals(Result.MALFORMED, SignatureVerifier.verify(SECRET, "garbage", body, 300, now));
        assertEquals(Result.MALFORMED, SignatureVerifier.verify(SECRET, "t=abc,v1=ff", body, 300, now));
    }
}
