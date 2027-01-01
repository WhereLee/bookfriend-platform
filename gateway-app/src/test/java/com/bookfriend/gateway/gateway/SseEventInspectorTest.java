package com.bookfriend.gateway.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.gateway.sse.SseEventInspector;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** MONEY-2: abnormal upstream usage values are ignored instead of blowing up settlement. */
class SseEventInspectorTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parseTokenCountRejectsNegativeFractionalOverflowAndAbsurdValues() {
        assertThat(SseEventInspector.parseTokenCount(mapper.valueToTree(12))).isEqualTo(12);
        assertThat(SseEventInspector.parseTokenCount(mapper.valueToTree(0))).isZero();
        assertThat(SseEventInspector.parseTokenCount(mapper.valueToTree(-1))).isNull();
        assertThat(SseEventInspector.parseTokenCount(mapper.valueToTree(1.5))).isNull();
        assertThat(SseEventInspector.parseTokenCount(mapper.valueToTree(9_000_000_000L)))
                .isNull();
        assertThat(SseEventInspector.parseTokenCount(mapper.valueToTree(10_000_001)))
                .isNull();
        assertThat(SseEventInspector.parseTokenCount(null)).isNull();
    }

    @Test
    void doneMarkerRequiresExactDataPayload() {
        assertThat(SseEventInspector.isDoneMarker("data: [DONE]\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isTrue();
        assertThat(SseEventInspector.isDoneMarker(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"text [DONE] more\"}}]}\n\n"
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .isFalse();
    }

    @Test
    void inspectIgnoresAbnormalUsageFields() {
        String frame = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":-5,\"completion_tokens\":99999999999}}\n\n";
        SseEventInspector.UsageFrame usage =
                SseEventInspector.inspect(frame.getBytes(java.nio.charset.StandardCharsets.UTF_8), mapper);
        assertThat(usage).isNotNull();
        assertThat(usage.promptTokens()).isNull();
        assertThat(usage.completionTokens()).isNull();
    }
}
