package com.bookfriend.gateway.support;

import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** Attachment storage switched to the filesystem backend: bytes leave the row, content-addressed file. */
@Tag("integration")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "bf.gateway.support.attachment-storage=file",
            "bf.gateway.support.attachment-dir=target/test-support-attachments"
        })
@ActiveProfiles("test")
@AutoConfigureObservability
class SupportAttachmentFileStorageIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";
    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final Path STORE = Path.of("target/test-support-attachments");

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private final List<Long> createdUsers = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        createdUsers.forEach(userId -> DbCleanup.deleteUser(jdbc, userId));
    }

    @Test
    void fileStorageKeepsBytesOutOfTheRowAndServesThemBack() throws Exception {
        Session reader = register("file-att");
        String ticketNo = json(postJson(
                                port,
                                "/api/me/tickets",
                                reader.accessToken(),
                                "{\"category\":\"OTHER\",\"subject\":\"文件存储附件验证\",\"description\":\"验证附件落在文件目录而不是数据库行里。\"}")
                        .body())
                .get("ticketNo")
                .asText();
        byte[] content = "文件存储附件验证：账本无重复结算。".getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> uploaded = upload(reader.accessToken(), ticketNo, content);
        assertThat(uploaded.statusCode()).isEqualTo(201);
        long attachmentId = json(uploaded.body()).get("id").asLong();

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT storage, storage_key, content, sha256 FROM support_ticket_attachments WHERE id = ?",
                attachmentId);
        assertThat(row.get("storage")).isEqualTo("FILE");
        assertThat(row.get("content")).isNull();
        String sha =
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        assertThat(row.get("storage_key")).isEqualTo(sha);
        assertThat(Files.exists(STORE.resolve(sha))).isTrue();
        assertThat(Files.readAllBytes(STORE.resolve(sha))).isEqualTo(content);

        HttpResponse<byte[]> downloaded =
                download(port, "/api/me/tickets/" + ticketNo + "/attachments/" + attachmentId, reader.accessToken());
        assertThat(downloaded.statusCode()).isEqualTo(200);
        assertThat(downloaded.body()).isEqualTo(content);
        assertThat(downloaded.headers().firstValue("X-Content-Type-Options").orElse(""))
                .isEqualTo("nosniff");
        Files.deleteIfExists(STORE.resolve(sha));
    }

    private HttpResponse<String> upload(String token, String ticketNo, byte[] content) throws Exception {
        String boundary = "----bfBoundary" + UUID.randomUUID().toString().replace("-", "");
        byte[] head = ("--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\"ledger.txt\"\r\n"
                        + "Content-Type: text/plain\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(head);
        out.write(content);
        out.write(tail);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/me/tickets/" + ticketNo + "/attachments"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static HttpResponse<byte[]> download(int port, String path, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        createdUsers.add(userId);
        return new Session(userId, body.get("accessToken").asText());
    }

    private record Session(long userId, String accessToken) {}
}
