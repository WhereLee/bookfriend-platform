package com.bookfriend.gateway.benchmark;

import com.bookfriend.gateway.common.api.ErrorCode;
import com.bookfriend.gateway.common.api.OpenAiErrorResponse;
import com.bookfriend.gateway.metering.service.CompletionEstimator;
import com.bookfriend.gateway.metering.service.CostCalculator;
import com.bookfriend.gateway.metering.service.TokenEstimator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * JMH micro-benchmarks for the request hot path (metering, cost math, error mapping). Run with
 * {@code scripts/run-jmh.sh}; results are recorded in {@code docs/benchmark.md}.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(1)
public class MeteringBenchmark {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private JsonNode chatRequest;
    private String[] replyChunks;
    private long inputPrice;
    private long outputPrice;

    @Setup
    public void setUp() throws Exception {
        replyChunks = new String[] {"Mock ", "upstream ", "reply."};
        inputPrice = Long.getLong("jmh.inputPrice", 2_000_000L);
        outputPrice = Long.getLong("jmh.outputPrice", 8_000_000L);
        chatRequest = objectMapper.readTree("""
                {"model":"bf-mock-1","stream":true,"max_tokens":512,
                 "messages":[{"role":"system","content":"你是 BookFriend 的读书讨论伙伴，请基于对话回答。"},
                             {"role":"user","content":"帮我总结一下第六章的核心冲突，并引用原文关键句。"}]}
                """);
    }

    @Benchmark
    public long costCalculator() {
        return CostCalculator.cost(1024, 512, inputPrice, outputPrice).amount();
    }

    @Benchmark
    public long tokenEstimatorPrompt() {
        return TokenEstimator.estimatePrompt(chatRequest, objectMapper);
    }

    @Benchmark
    public long completionEstimatorStreamingChunks() {
        CompletionEstimator estimator = new CompletionEstimator();
        for (String chunk : replyChunks) {
            estimator.add(chunk);
        }
        return estimator.tokens();
    }

    @Benchmark
    public OpenAiErrorResponse errorMapping() {
        return OpenAiErrorResponse.of(ErrorCode.RATE_LIMITED, "请求过于频繁，请稍后重试");
    }
}
