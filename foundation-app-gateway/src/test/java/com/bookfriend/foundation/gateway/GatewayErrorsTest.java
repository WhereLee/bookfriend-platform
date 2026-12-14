package com.bookfriend.foundation.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;




class GatewayErrorsTest {

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void jsonWithTopLevelCodeIsPassedThrough() {
        String upstream = "{\"code\":\"STATE_CONFLICT\",\"message\":\"m\",\"detail\":\"d\","
                + "\"request_id\":\"r\"}";
        assertEquals(upstream, GatewayErrors.wrap(409, utf8(upstream), "req-1"));
    }

    @Test
    void nonJsonBodyMentioningCodeIsWrapped() {
        String html = "<html><body>error: \"code\" missing</body></html>";
        String wrapped = GatewayErrors.wrap(502, utf8(html), "req-1");
        assertFalse(wrapped.equals(html), "非 JSON 正文不得原样透传");
        assertTrue(wrapped.contains("\"code\":\"UPSTREAM_ERROR\""), wrapped);
        assertTrue(wrapped.contains("\"request_id\":\"req-1\""), wrapped);
        assertTrue(wrapped.contains("error:"), "detail 应保留上游正文摘要");
    }

    @Test
    void jsonWithoutCodeFieldIsWrapped() {
        String onlyMessage = "{\"message\":\"the word code appears in a value\",\"detail\":\"nope\"}";
        assertFalse(GatewayErrors.declaresErrorCode(onlyMessage));
        String wrapped = GatewayErrors.wrap(500, utf8(onlyMessage), "req-2");
        assertTrue(wrapped.contains("\"code\":\"INTERNAL\""), wrapped);
        assertTrue(wrapped.contains("nope"), wrapped);
    }

    @Test
    void nestedOrNonObjectCodeDoesNotCount() {
        assertFalse(GatewayErrors.declaresErrorCode("[{\"code\":\"X\"}]"));
        assertFalse(GatewayErrors.declaresErrorCode("{\"error\":{\"code\":\"X\"}}"));
        assertFalse(GatewayErrors.declaresErrorCode("plain text with \"code\" substring"));
        assertFalse(GatewayErrors.declaresErrorCode(""));
        assertTrue(GatewayErrors.declaresErrorCode("{\"code\":\"X\"}"));
        assertTrue(GatewayErrors.declaresErrorCode("{\"detail\":\"d\",\"code\":null}"));
    }
}
