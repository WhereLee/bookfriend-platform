package com.bookfriend.foundation.core.payment;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public final class MockPayTestProcess {

    private static final Duration READY_TIMEOUT = Duration.ofSeconds(120);
    private static final String EXEC_JAR_PATTERN = "foundation-app-mockpay-*-exec.jar";

    private final int port;
    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final Path jar;
    private final Path logFile;
    private Process process;

    private MockPayTestProcess(int port, String jdbcUrl, String username, String password,
                               Path jar, Path logFile) {
        this.port = port;
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
        this.jar = jar;
        this.logFile = logFile;
    }

    public static MockPayTestProcess start(String jdbcUrl, String username, String password) {
        int port = freePort();
        Path jar = resolveJar();
        Path logFile = Path.of("target", "mockpay-e2e-" + port + ".log").toAbsolutePath();
        try {
            Files.createDirectories(logFile.getParent());
        } catch (IOException error) {
            throw new IllegalStateException("无法创建 mockpay 日志目录: " + logFile.getParent(), error);
        }
        MockPayTestProcess mockPay = new MockPayTestProcess(port, jdbcUrl, username, password, jar,
                logFile);
        Runtime.getRuntime().addShutdownHook(new Thread(mockPay::stop, "mockpay-e2e-shutdown"));
        mockPay.launch();
        return mockPay;
    }

    public int port() {
        return port;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    public Path logFile() {
        return logFile;
    }

    public boolean isRunning() {
        Process current = process;
        return current != null && current.isAlive();
    }

    public void stop() {
        Process current = process;
        process = null;
        if (current == null) {
            return;
        }
        current.destroy();
        try {
            if (!current.waitFor(10, TimeUnit.SECONDS)) {
                current.destroyForcibly();
                current.waitFor(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            current.destroyForcibly();
        }
    }

    public void startAgain() {
        if (isRunning()) {
            return;
        }
        launch();
    }

    private void launch() {
        ProcessBuilder builder = new ProcessBuilder(command());
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        try {
            process = builder.start();
        } catch (IOException error) {
            throw new IllegalStateException("启动 mockpay 子进程失败: " + command(), error);
        }
        awaitReady();
    }

    private List<String> command() {
        List<String> command = new ArrayList<>();
        String executable = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
                .contains("win") ? "java.exe" : "java";
        command.add(Path.of(System.getProperty("java.home"), "bin", executable).toString());
        command.add("-jar");
        command.add(jar.toString());
        command.add("--server.port=" + port);
        command.add("--spring.datasource.url=" + jdbcUrl);
        command.add("--spring.datasource.username=" + username);
        command.add("--spring.datasource.password=" + password);
        command.add("--bookfriend.channel.api-secret=" + PaymentTestSupport.CHANNEL_SECRET);
        command.add("--bookfriend.channel.callback-secret="
                + PaymentTestSupport.CALLBACK_SECRET);
        command.add("--bookfriend.channel.test-mode=true");
        command.add("--bookfriend.channel.pay-url-base=" + baseUrl());
        command.add("--bookfriend.channel.callback.poll-ms=50");
        command.add("--bookfriend.channel.callback.max-attempts=3");
        command.add("--bookfriend.channel.callback.retry-base-ms=100");
        command.add("--bookfriend.channel.callback.retry-max-ms=200");
        command.add("--bookfriend.channel.refund.completion-delay-ms=300");
        command.add("--bookfriend.channel.refund.completion-poll-ms=50");
        command.add("--bookfriend.channel.metrics-poll-ms=200");
        command.add("--spring.lifecycle.timeout-per-shutdown-phase=1s");
        command.add("--bookfriend.scheduling.await-termination-seconds=1");
        return command;
    }

    private void awaitReady() {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1))
                .build();
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            Process current = process;
            if (current != null && !current.isAlive()) {
                throw new IllegalStateException("mockpay 子进程提前退出 code=" + current.exitValue()
                        + "，日志:\n" + logTail());
            }
            try {
                HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                                URI.create(baseUrl() + "/actuator/health/readiness"))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() == 200 && response.body().contains("\"UP\"")) {
                    return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待 mockpay 就绪被中断", interrupted);
            } catch (Exception ignored) {
            }
            sleepQuietly(200L);
        }
        stop();
        throw new IllegalStateException("等待 mockpay 就绪超时 port=" + port + "，日志:\n"
                + logTail());
    }

    private String logTail() {
        try {
            if (!Files.exists(logFile)) {
                return "(无日志文件 " + logFile + ")";
            }
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            int from = Math.max(0, lines.size() - 80);
            return String.join(System.lineSeparator(), lines.subList(from, lines.size()));
        } catch (IOException error) {
            return "(读取日志失败: " + error + ")";
        }
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException error) {
            throw new IllegalStateException("无法分配空闲端口", error);
        }
    }

    private static Path resolveJar() {
        String explicit = System.getProperty("bookfriend.mockpay.jar");
        if (explicit != null && !explicit.isBlank()) {
            Path path = Path.of(explicit).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path;
            }
            throw new IllegalStateException("bookfriend.mockpay.jar 指向的文件不存在: " + path);
        }
        List<Path> directories = List.of(
                Path.of("..", "foundation-app-mockpay", "target"),
                Path.of("foundation-app-mockpay", "target"),
                Path.of("..", "..", "foundation-app-mockpay", "target"),
                Path.of("target"));
        for (Path directory : directories) {
            Path absolute = directory.toAbsolutePath().normalize();
            if (!Files.isDirectory(absolute)) {
                continue;
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(absolute,
                    EXEC_JAR_PATTERN)) {
                List<Path> matches = new ArrayList<>();
                for (Path match : stream) {
                    matches.add(match);
                }
                if (!matches.isEmpty()) {
                    matches.sort(Comparator.comparingLong(MockPayTestProcess::lastModified)
                            .reversed());
                    return matches.get(0);
                }
            } catch (IOException ignored) {
            }
        }
        throw new IllegalStateException("未找到 foundation-app-mockpay exec jar，请先执行 "
                + "mvn -B -ntp -pl foundation-app-mockpay -am package -DskipTests，"
                + "或通过 -Dbookfriend.mockpay.jar=<path> 指定；当前目录="
                + Path.of("").toAbsolutePath().normalize());
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException error) {
            return 0L;
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
