package com.bookfriend.virtualpay.crypto;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Converts raw base64 DER keys (as configured via environment) into PEM text for storage. */
public final class PemSupport {

    private PemSupport() {}

    public static String toPublicPem(String base64Der) {
        return toPem("PUBLIC KEY", base64Der);
    }

    public static String toPrivatePem(String base64Der) {
        return toPem("PRIVATE KEY", base64Der);
    }

    private static String toPem(String type, String base64Der) {
        byte[] der = Base64.getDecoder().decode(base64Der.replaceAll("\\s", ""));
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----";
    }
}
