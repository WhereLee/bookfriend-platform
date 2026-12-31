package com.bookfriend.gateway.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local controllable OpenAI-compatible upstream used by the {@code mock} profile and integration
 * tests. It supports streaming/non-streaming replies, tool-call deltas, deterministic usage numbers
 * and configurable TTFT / chunk interval.
 */
public class MockUpstreamServer {

    public static final String DEFAULT_API_KEY = "mock-upstream-key";
    public static final int PROMPT_TOKENS = 17;
    public static final int COMPLETION_TOKENS = 9;
    private static final Logger log = LoggerFactory.getLogger(MockUpstreamServer.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long CREATED = 1_735_600_000L;
    private static final String COMPLETION_ID = "chatcmpl-mock-1";
    private static final List<String> REPLY_CHUNKS = List.of("Mock ", "upstream ", "reply.");
    private static final List<String> TOOL_ARGUMENT_CHUNKS = List.of("{\"query\":", "\"mock\"}");

    private final int configuredPort;
    private final String apiKey;
    private volatile int ttftMs;
    private volatile int chunkIntervalMs;
    private volatile boolean includeUsage;
    private volatile int forceStatus;
    private volatile int abortAfterChunks;
    private HttpServer server;
    private ExecutorService executor;

    public MockUpstreamServer(int port, String apiKey, int ttftMs, int chunkIntervalMs, boolean includeUsage) {
        this.configuredPort = port;
        this.apiKey = apiKey;
        this.ttftMs = ttftMs;
        this.chunkIntervalMs = chunkIntervalMs;
        this.includeUsage = includeUsage;
    }

    public static MockUpstreamServer ofPort(int port) {
        return new MockUpstreamServer(port, DEFAULT_API_KEY, 0, 0, true);
    }

    public synchronized void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", configuredPort), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/v1/chat/completions", this::handleCompletions);
        server.createContext("/__mock/control", this::handleControl);
        server.start();
        log.info("mock upstream listening on 127.0.0.1:{}", server.getAddress().getPort());
    }

    public synchronized void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    public int port() {
        HttpServer current = server;
        return current == null ? configuredPort : current.getAddress().getPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port() + "/v1";
    }

    public void setTtftMs(int ttftMs) {
        this.ttftMs = ttftMs;
    }

    public void setChunkIntervalMs(int chunkIntervalMs) {
        this.chunkIntervalMs = chunkIntervalMs;
    }

    public void setIncludeUsage(boolean includeUsage) {
        this.includeUsage = includeUsage;
    }

    /** Forces every subsequent completions call to answer with this HTTP status (0 disables the fault). */
    public void setForceStatus(int forceStatus) {
        this.forceStatus = forceStatus;
    }

    /** Truncates streams after this many flushed data chunks without a terminating {@code [DONE]}. */
    public void setAbortAfterChunks(int abortAfterChunks) {
        this.abortAfterChunks = abortAfterChunks;
    }

    private void handleControl(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!("Bearer " + apiKey).equals(exchange.getRequestHeaders().getFirst("X-Mock-Control-Key"))) {
                writeJson(exchange, 403, errorBody("invalid mock control key"));
                return;
            }
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                writeJson(exchange, 200, MAPPER.writeValueAsBytes(controlState()));
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                writeJson(exchange, 405, errorBody("method not allowed"));
                return;
            }
            JsonNode body;
            try (var in = exchange.getRequestBody()) {
                body = MAPPER.readTree(in.readAllBytes());
            }
            if (body == null || !body.isObject()) {
                writeJson(exchange, 400, errorBody("invalid JSON body"));
                return;
            }
            if (body.has("ttftMs")) {
                setTtftMs(Math.max(0, body.get("ttftMs").asInt()));
            }
            if (body.has("chunkIntervalMs")) {
                setChunkIntervalMs(Math.max(0, body.get("chunkIntervalMs").asInt()));
            }
            if (body.has("includeUsage")) {
                setIncludeUsage(body.get("includeUsage").asBoolean());
            }
            if (body.has("forceStatus")) {
                setForceStatus(Math.max(0, body.get("forceStatus").asInt()));
            }
            if (body.has("abortAfterChunks")) {
                setAbortAfterChunks(Math.max(0, body.get("abortAfterChunks").asInt()));
            }
            writeJson(exchange, 200, MAPPER.writeValueAsBytes(controlState()));
        }
    }

    private ObjectNode controlState() {
        ObjectNode state = MAPPER.createObjectNode();
        state.put("ttftMs", ttftMs);
        state.put("chunkIntervalMs", chunkIntervalMs);
        state.put("includeUsage", includeUsage);
        state.put("forceStatus", forceStatus);
        state.put("abortAfterChunks", abortAfterChunks);
        return state;
    }

    private void handleCompletions(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                writeJson(exchange, 405, errorBody("method not allowed"));
                return;
            }
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (!("Bearer " + apiKey).equals(authorization)) {
                writeJson(exchange, 401, errorBody("invalid upstream api key"));
                return;
            }
            JsonNode request;
            try (var in = exchange.getRequestBody()) {
                request = MAPPER.readTree(in.readAllBytes());
            }
            if (request == null || !request.isObject()) {
                writeJson(exchange, 400, errorBody("invalid JSON body"));
                return;
            }
            int forced = forceStatus;
            if (forced != 0) {
                writeJson(exchange, forced, forcedErrorBody(forced));
                return;
            }
            String model = request.path("model").asText("mock-model");
            boolean stream = request.path("stream").asBoolean(false);
            boolean usageRequested =
                    request.path("stream_options").path("include_usage").asBoolean(false);
            String toolName = firstToolName(request);
            if (stream) {
                streamResponse(exchange, model, toolName, usageRequested);
            } else {
                nonStreamResponse(exchange, model, toolName);
            }
        }
    }

    private void streamResponse(HttpExchange exchange, String model, String toolName, boolean usageRequested)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        int abortLimit = abortAfterChunks;
        int flushed = 0;
        try {
            pause(ttftMs);
            StringBuilder head = new StringBuilder();
            head.append("data: ")
                    .append(chunk(model, "{\"role\":\"assistant\",\"content\":\"\"}", null))
                    .append("\n\n");
            writeAndFlush(out, head.toString());
            flushed++;
            if (abortLimit > 0 && flushed >= abortLimit) {
                exchange.close();
                return;
            }
            if (toolName != null) {
                String callId = "call_mock_1";
                String first = "{\"tool_calls\":[{\"index\":0,\"id\":\"" + callId
                        + "\",\"type\":\"function\",\"function\":{\"name\":\"" + toolName
                        + "\",\"arguments\":\"" + escapeJson(TOOL_ARGUMENT_CHUNKS.get(0)) + "\"}}]}";
                writeAndFlush(out, "data: " + chunk(model, first, null) + "\n\n");
                flushed++;
                if (abortLimit > 0 && flushed >= abortLimit) {
                    exchange.close();
                    return;
                }
                pause(chunkIntervalMs);
                String second = "{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\""
                        + escapeJson(TOOL_ARGUMENT_CHUNKS.get(1)) + "\"}}]}";
                writeAndFlush(out, "data: " + chunk(model, second, null) + "\n\n");
                flushed++;
                if (abortLimit > 0 && flushed >= abortLimit) {
                    exchange.close();
                    return;
                }
                writeAndFlush(out, "data: " + chunk(model, "{}", "tool_calls") + "\n\n");
            } else {
                for (String piece : REPLY_CHUNKS) {
                    pause(chunkIntervalMs);
                    String delta = "{\"content\":\"" + escapeJson(piece) + "\"}";
                    writeAndFlush(out, "data: " + chunk(model, delta, null) + "\n\n");
                    flushed++;
                    if (abortLimit > 0 && flushed >= abortLimit) {
                        exchange.close();
                        return;
                    }
                }
                writeAndFlush(out, "data: " + chunk(model, "{}", "stop") + "\n\n");
            }
            if (includeUsage && usageRequested) {
                writeAndFlush(out, "data: " + usageChunk() + "\n\n");
            }
            writeAndFlush(out, "data: [DONE]\n\n");
        } catch (IOException clientGone) {
            // client closed the connection; nothing to do for the mock
        }
    }

    private void nonStreamResponse(HttpExchange exchange, String model, String toolName) throws IOException {
        pause(ttftMs);
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", COMPLETION_ID);
        root.put("object", "chat.completion");
        root.put("created", CREATED);
        root.put("model", model);
        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        if (toolName != null) {
            message.putNull("content");
            ArrayNode calls = message.putArray("tool_calls");
            ObjectNode call = calls.addObject();
            call.put("id", "call_mock_1");
            call.put("type", "function");
            ObjectNode function = call.putObject("function");
            function.put("name", toolName);
            function.put("arguments", String.join("", TOOL_ARGUMENT_CHUNKS));
            choice.put("finish_reason", "tool_calls");
        } else {
            message.put("content", String.join("", REPLY_CHUNKS));
            choice.put("finish_reason", "stop");
        }
        if (includeUsage) {
            ObjectNode usage = root.putObject("usage");
            usage.put("prompt_tokens", PROMPT_TOKENS);
            usage.put("completion_tokens", COMPLETION_TOKENS);
            usage.put("total_tokens", PROMPT_TOKENS + COMPLETION_TOKENS);
        }
        writeJson(exchange, 200, MAPPER.writeValueAsBytes(root));
    }

    private static String firstToolName(JsonNode request) {
        JsonNode tools = request.get("tools");
        if (tools == null || !tools.isArray() || tools.isEmpty()) {
            return null;
        }
        String name = tools.get(0).path("function").path("name").asText("");
        return name.isBlank() ? "mock_tool" : name;
    }

    private static String chunk(String model, String deltaJson, String finishReason) {
        String finish = finishReason == null ? "null" : "\"" + finishReason + "\"";
        return "{\"id\":\"" + COMPLETION_ID + "\",\"object\":\"chat.completion.chunk\",\"created\":" + CREATED
                + ",\"model\":\"" + escapeJson(model) + "\",\"choices\":[{\"index\":0,\"delta\":" + deltaJson
                + ",\"finish_reason\":" + finish + "}]}";
    }

    private static String usageChunk() {
        return "{\"id\":\"" + COMPLETION_ID + "\",\"object\":\"chat.completion.chunk\",\"created\":" + CREATED
                + ",\"model\":\"mock\",\"choices\":[],\"usage\":{\"prompt_tokens\":" + PROMPT_TOKENS
                + ",\"completion_tokens\":" + COMPLETION_TOKENS + ",\"total_tokens\":"
                + (PROMPT_TOKENS + COMPLETION_TOKENS) + "}}";
    }

    private static byte[] forcedErrorBody(int status) {
        try {
            ObjectNode root = MAPPER.createObjectNode();
            ObjectNode error = root.putObject("error");
            error.put("message", "mock forced upstream error " + status);
            error.put("type", status == 429 ? "rate_limit_error" : "api_error");
            error.put("code", status == 429 ? "rate_limit_exceeded" : "mock_error");
            return MAPPER.writeValueAsBytes(root);
        } catch (IOException e) {
            return "{\"error\":{\"message\":\"mock forced error\"}}".getBytes(StandardCharsets.UTF_8);
        }
    }

    private static byte[] errorBody(String message) {
        try {
            ObjectNode root = MAPPER.createObjectNode();
            ObjectNode error = root.putObject("error");
            error.put("message", message);
            error.put("type", "invalid_request_error");
            error.put("code", "mock_error");
            return MAPPER.writeValueAsBytes(root);
        } catch (IOException e) {
            return "{\"error\":{\"message\":\"mock error\"}}".getBytes(StandardCharsets.UTF_8);
        }
    }

    private static void writeJson(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static void writeAndFlush(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void pause(int millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
