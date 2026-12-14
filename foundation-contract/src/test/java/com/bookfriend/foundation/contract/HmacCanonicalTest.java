package com.bookfriend.foundation.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.bookfriend.foundation.common.HmacSigner;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class HmacCanonicalTest {

    private static final String SECRET = "test-secret";
    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    @Test
    void canonical_matches_python_for_query_target_and_empty_body() {
        assertEquals(
                "GET\n/api/remote.mux?generation=1\n1750000000\n0123456789abcdef\n" + EMPTY_SHA256,
                HmacSigner.canonical(
                        "GET", "/api/remote.mux?generation=1", "1750000000", "0123456789abcdef", new byte[0]));
    }

    @Test
    void ws_handshake_vector_matches_python() {
        String signature = HmacSigner.sign(
                SECRET, "GET", "/api/remote.mux?generation=1", "1750000000", "0123456789abcdef", new byte[0]);
        assertEquals("db0144184012b8f5f4ba9eea30649d3184e0feea3023308b3b5bb5ed65a56c43", signature);
        assertTrue(HmacSigner.verify(
                SECRET, "GET", "/api/remote.mux?generation=1", "1750000000", "0123456789abcdef",
                new byte[0], signature));
    }

    @Test
    void query_order_and_body_are_signed() {
        byte[] body = "{\"text\":\"hi\"}".getBytes(StandardCharsets.UTF_8);
        String ab = HmacSigner.sign(SECRET, "POST", "/api/x?a=1&b=2", "1750000000", "0123456789abcdef", body);
        String ba = HmacSigner.sign(SECRET, "POST", "/api/x?b=2&a=1", "1750000000", "0123456789abcdef", body);
        assertNotEquals(ab, ba);
        assertFalse(HmacSigner.verify(
                SECRET, "POST", "/api/x?a=1&b=2", "1750000000", "0123456789abcdef",
                "{\"text\":\"ho\"}".getBytes(StandardCharsets.UTF_8), ab));
    }

    @Test
    void method_is_uppercased() {
        byte[] body = new byte[0];
        assertEquals(
                HmacSigner.sign(SECRET, "GET", "/api/x", "1750000000", "0123456789abcdef", body),
                HmacSigner.sign(SECRET, "get", "/api/x", "1750000000", "0123456789abcdef", body));
    }

    @Test
    void context_signature_is_raw_hmac_of_payload() {
        assertEquals(
                "d4eea4a936fc5077e570ef94f2e98b4041d137d53eb77fa6dfcaf63af5dc2e02",
                HmacSigner.hmacHex(SECRET,
                        "eyJzdWIiOiI0MiIsImV4cCI6MTc1MDAwMDAwMH0".getBytes(StandardCharsets.UTF_8)));
    }
}
