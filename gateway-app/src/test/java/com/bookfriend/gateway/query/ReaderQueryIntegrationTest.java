package com.bookfriend.gateway.query;

import static com.bookfriend.gateway.support.WebTestSupport.get;
import static com.bookfriend.gateway.support.WebTestSupport.json;
import static com.bookfriend.gateway.support.WebTestSupport.postJson;
import static com.bookfriend.gateway.support.WebTestSupport.uniqueEmail;
import static org.assertj.core.api.Assertions.assertThat;

import com.bookfriend.gateway.common.money.Micros;
import com.bookfriend.gateway.notify.service.NotificationService;
import com.bookfriend.gateway.support.DbCleanup;
import com.bookfriend.gateway.wallet.model.Bucket;
import com.bookfriend.gateway.wallet.service.WalletService;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

/** Reader query APIs: wallet snapshot, ledger/usage keyset pages + CSV, notification inbox. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
class ReaderQueryIntegrationTest {

    private static final String PASSWORD = "Reader#Passw0rd";

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    WalletService walletService;

    @Autowired
    NotificationService notificationService;

    @Autowired
    TransactionTemplate transactionTemplate;

    private final List<Long> userIds = new ArrayList<>();

    @BeforeEach
    void cleanAuditNoise() {
        jdbc.update("DELETE FROM audit_logs WHERE action = 'TEST_ACTION'");
    }

    @AfterEach
    void cleanUp() {
        for (Long userId : userIds) {
            DbCleanup.deleteUser(jdbc, userId);
        }
    }

    @Test
    void walletSnapshotLedgerKeysetPaginationAndCsv() throws Exception {
        Session session = register("wallet-q");
        transactionTemplate.executeWithoutResult(status -> walletService.applyGrant(
                session.userId(), Bucket.PACK, Micros.of(2_000_000), "TEST_GRANT", "query test a"));
        transactionTemplate.executeWithoutResult(status -> walletService.applyGrant(
                session.userId(), Bucket.PACK, Micros.of(3_000_000), "TEST_GRANT", "query test b"));
        Session other = register("wallet-other");

        HttpResponse<String> wallet = get(port, "/api/wallet", session.token(), null);
        assertThat(wallet.statusCode()).isEqualTo(200);
        JsonNode body = json(wallet.body());
        assertThat(body.get("packBalanceMicros").asLong()).isEqualTo(5_000_000L);
        assertThat(body.get("packHeldMicros").asLong()).isZero();
        assertThat(body.get("packAvailableMicros").asLong()).isEqualTo(5_000_000L);
        assertThat(body.get("totalAvailableMicros").asLong()).isEqualTo(5_000_000L);
        assertThat(body.get("subBalanceMicros").asLong()).isZero();

        HttpResponse<String> ledger = get(port, "/api/wallet/ledger", session.token(), null);
        assertThat(ledger.statusCode()).isEqualTo(200);
        JsonNode page = json(ledger.body());
        assertThat(page.get("items")).hasSize(2);
        assertThat(page.get("nextBeforeId").isNull()).isTrue();
        List<String> accountTypes = new ArrayList<>();
        page.get("items")
                .forEach(item -> accountTypes.add(item.get("accountType").asText()));
        assertThat(accountTypes).containsExactly("USER_PACK", "USER_PACK");
        assertThat(page.get("items").get(0).get("entryType").asText()).isEqualTo("TEST_GRANT");
        assertThat(page.get("items").get(0).get("amountMicros").asLong()).isEqualTo(3_000_000L);
        assertThat(page.get("items").get(1).get("amountMicros").asLong()).isEqualTo(2_000_000L);

        HttpResponse<String> firstPage = get(port, "/api/wallet/ledger?limit=1", session.token(), null);
        JsonNode first = json(firstPage.body());
        assertThat(first.get("items")).hasSize(1);
        long cursor = first.get("nextBeforeId").asLong();
        HttpResponse<String> secondPage =
                get(port, "/api/wallet/ledger?limit=1&beforeId=" + cursor, session.token(), null);
        JsonNode second = json(secondPage.body());
        assertThat(second.get("items")).hasSize(1);
        assertThat(second.get("nextBeforeId").isNull()).isTrue();
        assertThat(second.get("items").get(0).get("id").asLong())
                .isLessThan(first.get("items").get(0).get("id").asLong());

        HttpResponse<String> badLimit = get(port, "/api/wallet/ledger?limit=0", session.token(), null);
        assertThat(badLimit.statusCode()).isEqualTo(400);
        assertThat(json(badLimit.body()).get("error").get("code").asText()).isEqualTo("INVALID_REQUEST");
        HttpResponse<String> tooLarge = get(port, "/api/wallet/ledger?limit=201", session.token(), null);
        assertThat(tooLarge.statusCode()).isEqualTo(400);

        HttpResponse<String> csv = get(port, "/api/wallet/ledger.csv", session.token(), null);
        assertThat(csv.statusCode()).isEqualTo(200);
        assertThat(csv.headers().firstValue("Content-Type").orElse("")).contains("text/csv");
        assertThat(csv.headers().firstValue("Content-Disposition").orElse("")).contains("wallet-ledger.csv");
        String[] lines = csv.body().trim().split("\\r?\\n");
        assertThat(lines).hasSize(3);
        assertThat(lines[0])
                .isEqualTo("id,entry_group,account_type,entry_type,amount_micros,request_id,refund_no,note,created_at");
        assertThat(csv.body()).contains("USER_PACK").contains("TEST_GRANT").contains("query test b");

        HttpResponse<String> otherWallet = get(port, "/api/wallet", other.token(), null);
        assertThat(json(otherWallet.body()).get("totalAvailableMicros").asLong())
                .isZero();
        HttpResponse<String> otherLedger = get(port, "/api/wallet/ledger", other.token(), null);
        assertThat(json(otherLedger.body()).get("items")).isEmpty();
    }

    @Test
    void usageRequestsKeysetPaginationAndCsv() throws Exception {
        Session session = register("usage-q");
        insertChatRequest(session.userId(), "bf-mock-1", "COMPLETED", "SETTLED", 10, 5, 100L);
        insertChatRequest(session.userId(), "bf-mock-1", "COMPLETED", "SETTLED", 20, 8, 200L);
        insertChatRequest(session.userId(), "bf-mock-tools", "UPSTREAM_FAILED", "RELEASED", null, null, 0L);

        HttpResponse<String> first = get(port, "/api/usage/requests?limit=2", session.token(), null);
        assertThat(first.statusCode()).isEqualTo(200);
        JsonNode firstPage = json(first.body());
        assertThat(firstPage.get("items")).hasSize(2);
        assertThat(firstPage.get("items").get(0).get("model").asText()).isEqualTo("bf-mock-tools");
        assertThat(firstPage.get("items").get(0).get("status").asText()).isEqualTo("UPSTREAM_FAILED");
        assertThat(firstPage.get("items").get(1).get("costMicros").asLong()).isEqualTo(200L);
        long cursor = firstPage.get("nextBeforeId").asLong();

        HttpResponse<String> second =
                get(port, "/api/usage/requests?limit=2&beforeId=" + cursor, session.token(), null);
        JsonNode secondPage = json(second.body());
        assertThat(secondPage.get("items")).hasSize(1);
        assertThat(secondPage.get("items").get(0).get("costMicros").asLong()).isEqualTo(100L);
        assertThat(secondPage.get("nextBeforeId").isNull()).isTrue();

        HttpResponse<String> csv = get(port, "/api/usage/requests.csv", session.token(), null);
        assertThat(csv.statusCode()).isEqualTo(200);
        assertThat(csv.headers().firstValue("Content-Type").orElse("")).contains("text/csv");
        String[] lines = csv.body().trim().split("\\r?\\n");
        assertThat(lines).hasSize(4);
        assertThat(lines[0]).startsWith("request_id,model,stream,status,settle_status");
        assertThat(csv.body()).contains("bf-mock-tools").contains("UPSTREAM_FAILED");

        HttpResponse<String> badLimit = get(port, "/api/usage/requests?limit=500", session.token(), null);
        assertThat(badLimit.statusCode()).isEqualTo(400);
        assertThat(json(badLimit.body()).get("error").get("code").asText()).isEqualTo("INVALID_REQUEST");
    }

    @Test
    void usageRequestDetailReturnsPriceSnapshotAndHidesOtherUsersRecords() throws Exception {
        Session owner = register("usage-detail-a");
        Session other = register("usage-detail-b");
        String requestId =
                "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
        jdbc.update(
                "INSERT INTO chat_requests (request_id, user_id, model, stream, status, settle_status, usage_source, "
                        + "prompt_tokens, completion_tokens, hold_micros, cost_micros, price_rule_id, "
                        + "input_unit_price, output_unit_price, created_at, finished_at) "
                        + "VALUES (?, ?, 'bf-mock-1', 1, 'COMPLETED', 'SETTLED', 'ESTIMATED', 120, 30, 123456, 4500, "
                        + "7, 2000000, 8000000, ?, ?)",
                requestId,
                owner.userId(),
                Timestamp.from(Instant.now()),
                Timestamp.from(Instant.now()));

        HttpResponse<String> mine = get(port, "/api/usage/requests/" + requestId, owner.token(), null);
        assertThat(mine.statusCode()).isEqualTo(200);
        JsonNode detail = json(mine.body());
        assertThat(detail.get("requestId").asText()).isEqualTo(requestId);
        assertThat(detail.get("model").asText()).isEqualTo("bf-mock-1");
        assertThat(detail.get("costMicros").asLong()).isEqualTo(4500L);
        assertThat(detail.get("holdMicros").asLong()).isEqualTo(123456L);
        assertThat(detail.get("priceRuleId").asLong()).isEqualTo(7L);
        assertThat(detail.get("inputUnitPriceMicrosPerMillion").asLong()).isEqualTo(2000000L);
        assertThat(detail.get("outputUnitPriceMicrosPerMillion").asLong()).isEqualTo(8000000L);
        assertThat(detail.get("usageSource").asText()).isEqualTo("ESTIMATED");

        HttpResponse<String> foreign = get(port, "/api/usage/requests/" + requestId, other.token(), null);
        assertThat(foreign.statusCode()).isEqualTo(404);
        assertThat(json(foreign.body()).get("error").get("code").asText()).isEqualTo("NOT_FOUND");

        HttpResponse<String> missing = get(port, "/api/usage/requests/bfreq_missing", owner.token(), null);
        assertThat(missing.statusCode()).isEqualTo(404);

        HttpResponse<String> anonymous = get(port, "/api/usage/requests/" + requestId, null, null);
        assertThat(anonymous.statusCode()).isEqualTo(401);
    }

    @Test
    void notificationInboxUnreadFilterReadOwnershipAndPagination() throws Exception {
        Session session = register("notif-q");
        Session other = register("notif-other");
        transactionTemplate.executeWithoutResult(status -> walletService.applyGrant(
                session.userId(), Bucket.PACK, Micros.of(5_000_000), "TEST_GRANT", "query test"));
        notificationService.paymentSucceeded("bfpay_q1", session.userId(), 1000L, 2_000_000L, "pack-x");

        HttpResponse<String> list = get(port, "/api/notifications", session.token(), null);
        assertThat(list.statusCode()).isEqualTo(200);
        JsonNode page = json(list.body());
        assertThat(page.get("items")).hasSize(1);
        assertThat(page.get("unreadCount").asInt()).isEqualTo(1);
        assertThat(page.get("nextBeforeId").isNull()).isTrue();
        JsonNode item = page.get("items").get(0);
        assertThat(item.get("kind").asText()).isEqualTo("PAYMENT_OK");
        assertThat(item.get("read").asBoolean()).isFalse();
        long notificationId = item.get("id").asLong();

        assertThat(get(port, "/api/notifications?unreadOnly=true", session.token(), null)
                        .body())
                .contains("\"unreadCount\":1");

        HttpResponse<String> foreignRead =
                postJson(port, "/api/notifications/" + notificationId + "/read", other.token(), "{}");
        assertThat(foreignRead.statusCode()).isEqualTo(404);
        assertThat(json(foreignRead.body()).get("error").get("code").asText()).isEqualTo("NOT_FOUND");
        assertThat(json(get(port, "/api/notifications", session.token(), null).body())
                        .get("unreadCount")
                        .asInt())
                .isEqualTo(1);

        HttpResponse<String> read =
                postJson(port, "/api/notifications/" + notificationId + "/read", session.token(), "{}");
        assertThat(read.statusCode()).isEqualTo(204);
        HttpResponse<String> afterRead = get(port, "/api/notifications", session.token(), null);
        assertThat(json(afterRead.body()).get("unreadCount").asInt()).isZero();
        assertThat(json(afterRead.body()).get("items").get(0).get("read").asBoolean())
                .isTrue();
        assertThat(postJson(port, "/api/notifications/" + notificationId + "/read", session.token(), "{}")
                        .statusCode())
                .isEqualTo(204);

        notificationService.paymentSucceeded("bfpay_q2", session.userId(), 1000L, 2_000_000L, "pack-x");
        notificationService.paymentSucceeded("bfpay_q3", session.userId(), 1000L, 2_000_000L, "pack-x");
        HttpResponse<String> paged = get(port, "/api/notifications?limit=2", session.token(), null);
        JsonNode pagedBody = json(paged.body());
        assertThat(pagedBody.get("items")).hasSize(2);
        assertThat(pagedBody.get("nextBeforeId").isNull()).isFalse();
        assertThat(pagedBody.get("unreadCount").asInt()).isEqualTo(2);
        long cursor = pagedBody.get("nextBeforeId").asLong();
        JsonNode tail = json(get(port, "/api/notifications?limit=2&beforeId=" + cursor, session.token(), null)
                .body());
        assertThat(tail.get("items")).hasSize(1);
        assertThat(tail.get("nextBeforeId").isNull()).isTrue();

        HttpResponse<String> readAll = postJson(port, "/api/notifications/read-all", session.token(), "{}");
        assertThat(readAll.statusCode()).isEqualTo(200);
        assertThat(json(readAll.body()).get("updated").asInt()).isEqualTo(2);
        assertThat(json(get(port, "/api/notifications?unreadOnly=true", session.token(), null)
                                .body())
                        .get("items"))
                .isEmpty();
        // duplicate dedupe key stays single row
        notificationService.paymentSucceeded("bfpay_q1", session.userId(), 1000L, 2_000_000L, "pack-x");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND dedupe_key = 'payment_ok:bfpay_q1'",
                        Integer.class,
                        session.userId()))
                .isEqualTo(1);
        assertThat(json(get(port, "/api/notifications", other.token(), null).body())
                        .get("items"))
                .isEmpty();
        // zero-balance reader gets exactly one LOW_BALANCE per UTC day
        notificationService.maybeLowBalance(other.userId());
        notificationService.maybeLowBalance(other.userId());
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'LOW_BALANCE'",
                        Integer.class,
                        other.userId()))
                .isEqualTo(1);
    }

    private void insertChatRequest(
            long userId,
            String model,
            String status,
            String settleStatus,
            Integer prompt,
            Integer completion,
            long cost) {
        String requestId =
                "bfreq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 26);
        jdbc.update(
                "INSERT INTO chat_requests (request_id, user_id, model, stream, status, settle_status, usage_source, "
                        + "prompt_tokens, completion_tokens, hold_micros, cost_micros, created_at, finished_at) "
                        + "VALUES (?, ?, ?, 0, ?, ?, 'UPSTREAM', ?, ?, 1000, ?, ?, ?)",
                requestId,
                userId,
                model,
                status,
                settleStatus,
                prompt,
                completion,
                cost,
                Timestamp.from(Instant.now().plusSeconds((long) (Math.random() * 100))),
                Timestamp.from(Instant.now()));
    }

    private Session register(String prefix) throws Exception {
        String email = uniqueEmail(prefix);
        HttpResponse<String> response = postJson(
                port, "/api/auth/register", null, "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json(response.body());
        long userId = body.get("user").get("id").asLong();
        userIds.add(userId);
        return new Session(userId, body.get("accessToken").asText());
    }

    private record Session(long userId, String token) {}
}
