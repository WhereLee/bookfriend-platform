package com.bookfriend.foundation.common.payment;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

public final class PaymentChannelProtocol {

    public static final String TS_HEADER = "X-Payment-Timestamp";
    public static final String NONCE_HEADER = "X-Payment-Nonce";
    public static final String SIG_HEADER = "X-Payment-Signature";
    public static final String CALLBACK_PATH = "/api/payments/mock/callback";

    private static final HexFormat HEX = HexFormat.of();

    private PaymentChannelProtocol() {
    }

    public static String callbackTarget(String notifyUrl) {
        if (notifyUrl == null || notifyUrl.isBlank()) {
            throw new IllegalArgumentException("回调地址不能为空");
        }
        URI uri = URI.create(notifyUrl.trim());
        String path = uri.getRawPath();
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("回调地址缺少路径");
        }
        return path;
    }

    public static String sha256Hex(byte[] payload) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(payload == null ? new byte[0] : payload));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    public static String sha256Hex(String payload) {
        return sha256Hex((payload == null ? "" : payload).getBytes(StandardCharsets.UTF_8));
    }
}
