package com.bookfriend.gateway.metering;

import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.metering.service.CompletionEstimator;
import com.bookfriend.gateway.metering.service.CostCalculator;
import com.bookfriend.gateway.metering.service.TokenEstimator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** Unit tests for the versioned estimation rule and cost formula (independent literal expectations). */
class MeteringUnitTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void estimatorCountsAsciiFourToOneAndOtherCharactersOneToOneRoundingUp() {
        assertThat(TokenEstimator.VERSION).isEqualTo("v1");
        assertThat(TokenEstimator.estimateText("")).isZero();
        assertThat(TokenEstimator.estimateText("abcd")).isEqualTo(1L);
        assertThat(TokenEstimator.estimateText("abcde")).isEqualTo(2L);
        assertThat(TokenEstimator.estimateText("你好")).isEqualTo(2L);
        assertThat(TokenEstimator.estimateText("a你")).isEqualTo(2L);
        assertThat(TokenEstimator.estimateText("abcdefgh")).isEqualTo(2L);
    }

    @Test
    void promptEstimateCoversSerializedMessagesAndTools() throws Exception {
        String raw = "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"search_text\"}}]}";
        JsonNode root = mapper.readTree(raw);
        String messagesJson = mapper.writeValueAsString(root.get("messages"));
        String toolsJson = mapper.writeValueAsString(root.get("tools"));
        long expected = independentEstimate(messagesJson) + independentEstimate(toolsJson);
        assertThat(TokenEstimator.estimatePrompt(root, mapper))
                .isEqualTo(expected)
                .isPositive();

        JsonNode messagesOnly = mapper.readTree("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertThat(TokenEstimator.estimatePrompt(messagesOnly, mapper))
                .isEqualTo(independentEstimate(mapper.writeValueAsString(messagesOnly.get("messages"))))
                .isEqualTo(8L);
    }

    @Test
    void completionEstimatorAccumulatesFragmentsBeforeRounding() {
        CompletionEstimator estimator = new CompletionEstimator();
        estimator.add("abc");
        estimator.add("de");
        assertThat(estimator.tokens()).isEqualTo(2L);
        estimator.add("你好");
        assertThat(estimator.tokens()).isEqualTo(4L);
    }

    @Test
    void costRoundsUpOncePerRequestUsingBigIntegerPrecision() {
        assertThat(CostCalculator.cost(0, 0, 2_000_000, 8_000_000).amount()).isZero();
        assertThat(CostCalculator.cost(1, 0, 1, 0).amount()).isEqualTo(1L);
        assertThat(CostCalculator.cost(0, 1, 0, 1).amount()).isEqualTo(1L);
        assertThat(CostCalculator.cost(1_000_000, 0, 2_000_000, 8_000_000).amount())
                .isEqualTo(2_000_000L);
        assertThat(CostCalculator.cost(100, 50, 2_000_000, 8_000_000).amount()).isEqualTo(600L);
        assertThat(CostCalculator.cost(41, 13, 2_000_000, 8_000_000).amount()).isEqualTo(186L);
        assertThat(CostCalculator.cost(1_000_000_000L, 1_000_000_000L, 1_000_000L, 1_000_000L)
                        .amount())
                .isEqualTo(2_000_000_000L);
        assertThat(CostCalculator.cost(1, 0, 1_000_000, 0).amount()).isEqualTo(1L);
    }

    private static long independentEstimate(String text) {
        long ascii = 0;
        long other = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) <= 0x7F) {
                ascii++;
            } else {
                other++;
            }
        }
        return (ascii + 3) / 4 + other;
    }
}
