package com.bookfriend.gateway.metering.service;

/**
 * Accumulates character counters for streamed completion deltas ({@code delta.content} and
 * {@code delta.tool_calls[].function.arguments}) without retaining the generated text.
 */
public final class CompletionEstimator {

    private long ascii;
    private long other;

    public void add(String fragment) {
        if (fragment == null || fragment.isEmpty()) {
            return;
        }
        for (int i = 0; i < fragment.length(); ) {
            int codePoint = fragment.codePointAt(i);
            i += Character.charCount(codePoint);
            if (codePoint <= 0x7F) {
                ascii++;
            } else {
                other++;
            }
        }
    }

    public long tokens() {
        return (ascii + 3) / 4 + other;
    }
}
