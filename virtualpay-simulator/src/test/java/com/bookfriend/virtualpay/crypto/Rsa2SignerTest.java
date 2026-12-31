package com.bookfriend.virtualpay.crypto;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class Rsa2SignerTest {

    private final KeyPair keyPair = Rsa2Signer.generateKeyPair();

    @Test
    void canonicalStringSortsByAsciiAndDropsBlankAndSignFields() {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("tradeNo", "T100");
        params.put("appId", "bf_gateway");
        params.put("empty", "");
        params.put("sign", "should-be-ignored");
        params.put("sign_type", "RSA2");
        params.put("amountFen", "1990");
        params.put("nullValue", null);

        assertThat(Rsa2Signer.canonicalString(params)).isEqualTo("amountFen=1990&appId=bf_gateway&tradeNo=T100");
    }

    @Test
    void signAndVerifyRoundTrip() {
        String content = "amountFen=1990&appId=bf_gateway&outTradeNo=ord_1&timestamp=1767070000000";
        String signature = Rsa2Signer.sign(content, keyPair.getPrivate());

        assertThat(signature).isNotBlank();
        assertThat(Rsa2Signer.verify(content, signature, keyPair.getPublic())).isTrue();
        assertThat(Rsa2Signer.verify(content + "&tampered=1", signature, keyPair.getPublic()))
                .isFalse();
        assertThat(Rsa2Signer.verify(
                        content, signature, Rsa2Signer.generateKeyPair().getPublic()))
                .isFalse();
    }

    @Test
    void verifyReturnsFalseForMalformedSignature() {
        assertThat(Rsa2Signer.verify("content", "not-base64!!", keyPair.getPublic()))
                .isFalse();
        assertThat(Rsa2Signer.verify("content", "", keyPair.getPublic())).isFalse();
    }

    @Test
    void pemRoundTripRestoresWorkingKeys() {
        String privatePem = Rsa2Signer.toPem(keyPair.getPrivate());
        String publicPem = Rsa2Signer.toPem(keyPair.getPublic());
        assertThat(privatePem).contains("BEGIN PRIVATE KEY").contains("END PRIVATE KEY");
        assertThat(publicPem).contains("BEGIN PUBLIC KEY").contains("END PUBLIC KEY");

        PrivateKey parsedPrivate = Rsa2Signer.parsePrivateKey(privatePem);
        PublicKey parsedPublic = Rsa2Signer.parsePublicKey(publicPem);
        String content = "hello-virtualpay";
        String signature = Rsa2Signer.sign(content, parsedPrivate);
        assertThat(Rsa2Signer.verify(content, signature, parsedPublic)).isTrue();
    }

    @Test
    void constantTimeEqualsHandlesNullAndMismatch() {
        assertThat(Rsa2Signer.constantTimeEquals("abc", "abc")).isTrue();
        assertThat(Rsa2Signer.constantTimeEquals("abc", "abd")).isFalse();
        assertThat(Rsa2Signer.constantTimeEquals(null, "abc")).isFalse();
        assertThat(Rsa2Signer.constantTimeEquals("abc", null)).isFalse();
    }
}
