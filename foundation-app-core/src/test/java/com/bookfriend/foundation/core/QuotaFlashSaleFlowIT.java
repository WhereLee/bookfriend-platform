package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.account.persistence.UserMapper;
import com.bookfriend.foundation.catalog.domain.Product;
import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.flashsale.domain.Activity;
import com.bookfriend.foundation.flashsale.domain.ActivityStats;
import com.bookfriend.foundation.flashsale.service.FlashSaleReleaseService;
import com.bookfriend.foundation.flashsale.service.FlashSaleService;
import com.bookfriend.foundation.flashsale.service.FlashSaleExceptions;
import com.bookfriend.foundation.order.domain.OrderStatus;
import com.bookfriend.foundation.order.service.OrderService;
import com.bookfriend.foundation.quota.service.QuotaService;
import com.bookfriend.foundation.wallet.domain.WalletAccount;
import com.bookfriend.foundation.wallet.persistence.TokenLedgerMapper;
import com.bookfriend.foundation.wallet.service.WalletExceptions;
import com.bookfriend.foundation.wallet.service.WalletService;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class QuotaFlashSaleFlowIT {

    static final Path UPLOAD_DIR;

    static {
        try {
            UPLOAD_DIR = Files.createTempDirectory("bookfriend-uploads-");
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4.13");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestSupport.register(registry);
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("bookfriend.uploads.dir", UPLOAD_DIR::toString);
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private UserMapper users;

    @Autowired
    private ProductService products;

    @Autowired
    private WalletService wallet;

    @Autowired
    private QuotaService quota;

    @Autowired
    private FlashSaleService flashSales;

    @Autowired
    private FlashSaleReleaseService releaseService;

    @Autowired
    private OrderService orders;

    @Autowired
    private TokenLedgerMapper tokenLedger;

    @Autowired
    private Clock clock;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void quotaAndFlashSaleLifecycle() throws Exception {
        String alice = register("alice");
        String bob = register("bob");
        String carol = register("carol");
        long aliceId = users.findByUsername("alice").id();
        long bobId = users.findByUsername("bob").id();

        LocalDateTime now = LocalDateTime.now(clock);
        assertTrue(wallet.issueOrderCredits(aliceId, 9001, 1000, now));

        var reservation = quota.reserve(aliceId, "s1", "m1", "chat", 500);
        assertEquals(500, reservation.reservedCredits());
        assertEquals("RESERVED", reservation.status());
        assertEquals(reservation.reservationNo(),
                quota.reserve(aliceId, "s1", "m1", "chat", 500).reservationNo());
        WalletAccount frozen = wallet.account(aliceId);
        assertEquals(500, frozen.availableCredits());
        assertEquals(500, frozen.frozenCredits());

        var settled = quota.settle(aliceId, usage(reservation.reservationNo(), 2000, 1000));
        assertEquals("SETTLED", settled.status());
        assertEquals(4, settled.actualCredits());
        assertEquals(0, settled.unbilledCredits());
        assertEquals(996, wallet.account(aliceId).availableCredits());
        assertEquals(0, wallet.account(aliceId).frozenCredits());
        var settledAgain = quota.settle(aliceId, usage(reservation.reservationNo(), 2000, 1000));
        assertTrue(settledAgain.charged());
        assertEquals(996, wallet.account(aliceId).availableCredits());

        var released = quota.reserve(aliceId, "s1", "m2", "chat", 100);
        quota.release(released.reservationNo());
        assertEquals(996, wallet.account(aliceId).availableCredits());
        assertEquals("RELEASED", quota.get(released.reservationNo()).status());
        var late = quota.settle(aliceId, usage(released.reservationNo(), 1000, 0));
        assertTrue(late.charged());
        assertEquals(0, late.unbilledCredits());
        assertEquals(995, wallet.account(aliceId).availableCredits());

        var expiring = quota.reserve(aliceId, "s1", "m3", "chat", 100);
        assertEquals(1, quota.expireExpired(now.plusMinutes(31)));
        assertEquals("EXPIRED", quota.get(expiring.reservationNo()).status());
        assertEquals(995, wallet.account(aliceId).availableCredits());
        assertEquals(0, wallet.account(aliceId).frozenCredits());

        assertThrows(WalletExceptions.InsufficientCreditsException.class,
                () -> quota.reserve(bobId, "s2", "m1", "chat", 100));

        Product pack = products.create("flash-pack", "秒杀包", 100, 100);
        Activity activity = flashSales.create(pack.id(), "限时秒杀", 5000, 3, 1,
                now.minusMinutes(1), now.plusHours(1));
        assertEquals("ACTIVE", activity.status());

        String first = purchase("/api/flashsales/" + activity.id() + "/orders", alice, "f-1");
        long aliceOrder = number(first, "$.id");
        assertEquals(50, number(first, "$.amountCents"));
        String repeated = purchase("/api/flashsales/" + activity.id() + "/orders", alice, "f-1");
        assertEquals(aliceOrder, number(repeated, "$.id"));

        mvc.perform(post("/api/flashsales/" + activity.id() + "/orders")
                        .header("Authorization", "Bearer " + alice)
                        .header("Idempotency-Key", "f-4"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("LIMIT_REACHED"));

        purchase("/api/flashsales/" + activity.id() + "/orders", bob, "f-2");
        purchase("/api/flashsales/" + activity.id() + "/orders", carol, "f-3");
        mvc.perform(post("/api/flashsales/" + activity.id() + "/orders")
                        .header("Authorization", "Bearer " + register("dave"))
                        .header("Idempotency-Key", "f-5"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("SOLD_OUT"));
        assertEquals(3, flashSales.get(activity.id()).sold());

        jdbc.update("UPDATE ord_orders SET expires_at = ? WHERE status = 'PENDING_PAYMENT'",
                LocalDateTime.now(clock).minusSeconds(1));
        orders.closeExpired(0, 100);
        releaseService.runOnce();
        assertEquals(0, flashSales.get(activity.id()).sold());
        assertNotEquals(0, aliceOrder);

        String repurchased = purchase("/api/flashsales/" + activity.id() + "/orders", alice, "f-6");
        assertTrue(number(repurchased, "$.id") > 0);
        assertEquals(1, flashSales.get(activity.id()).sold());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void flashSaleNoOversellUnderConcurrency() throws Exception {
        LocalDateTime now = LocalDateTime.now(clock);
        Product pack = products.create("conc-pack", "并发包", 300, 300);
        Activity activity = flashSales.create(pack.id(), "并发秒杀", 0, 5, 1,
                now.minusMinutes(1), now.plusHours(1));
        List<Long> userIds = new ArrayList<>();
        for (int index = 0; index < 200; index++) {
            String username = "cuser" + index;
            users.insert(username, "not-a-real-hash", username, "USER", "ACTIVE", false, now);
            userIds.add(users.findByUsername(username).id());
        }
        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch ready = new CountDownLatch(32);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger success = new AtomicInteger();
        List<Exception> unexpected = Collections.synchronizedList(new ArrayList<>());
        for (long userId : userIds) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    flashSales.purchase(userId, activity.id(), "conc-" + userId);
                    success.incrementAndGet();
                } catch (FlashSaleExceptions.SoldOutException
                         | FlashSaleExceptions.LimitReachedException expected) {

                } catch (Exception error) {
                    unexpected.add(error);
                }
            });
        }
        assertTrue(ready.await(30, TimeUnit.SECONDS));
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(120, TimeUnit.SECONDS));
        assertEquals(5, success.get());
        assertEquals(5, flashSales.get(activity.id()).sold());
        assertTrue(unexpected.isEmpty(), () -> "unexpected errors: " + unexpected);
    }

    @Test
    void flashSaleCancelReleasesAllocation() throws Exception {
        LocalDateTime now = LocalDateTime.now(clock);
        Product pack = products.create("cancel-flash-pack", "取消秒杀包", 100, 100);
        Activity activity = flashSales.create(pack.id(), "取消秒杀", 5000, 1, 1,
                now.minusMinutes(1), now.plusHours(1));
        String token = register("cancelflash");
        long userId = users.findByUsername("cancelflash").id();

        String created = purchase("/api/flashsales/" + activity.id() + "/orders",
                token, "cancel-f-1");
        long orderId = number(created, "$.id");
        assertEquals(1, flashSales.get(activity.id()).sold());

        mvc.perform(post("/api/orders/" + orderId + "/cancel")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
        releaseService.runOnce();
        assertEquals(0, flashSales.get(activity.id()).sold());

        String repurchased = purchase("/api/flashsales/" + activity.id() + "/orders",
                token, "cancel-f-2");
        assertNotEquals(orderId, number(repurchased, "$.id"));
        assertEquals(1, flashSales.get(activity.id()).sold());
        assertEquals(0L, tokenLedger.imbalance());
    }

    @Test
    void flashSaleLifecycleStatsAndReconciliation() throws Exception {
        LocalDateTime now = LocalDateTime.now(clock);
        Product pack = products.create("life-pack", "生命周期包", 100, 100);
        Activity scheduled = flashSales.create(pack.id(), "未来活动", 1000, 2, 1,
                now.plusHours(1), now.plusHours(2), 3);
        assertEquals("SCHEDULED", scheduled.status());
        assertEquals(3, scheduled.paymentTimeoutMinutes());
        assertEquals("UPCOMING", flashSales.stats(scheduled.id()).effectiveStatus());

        jdbc.update("UPDATE fs_activities SET starts_at = ?, ends_at = ? WHERE id = ?",
                now.minusMinutes(1), now.plusHours(1), scheduled.id());
        assertTrue(flashSales.activateDue() >= 1);
        assertEquals("ACTIVE", flashSales.get(scheduled.id()).status());
        String stockKey = "bf:fs:{" + scheduled.id() + "}:stock";
        assertEquals("2", redis.opsForValue().get(stockKey));

        String alice = register("lifeuser");
        mvc.perform(get("/api/flashsales/" + scheduled.id())
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.remaining").value(2))
                .andExpect(jsonPath("$.progressBp").value(0));

        String created = purchase("/api/flashsales/" + scheduled.id() + "/orders",
                alice, "life-f-1");
        long orderId = number(created, "$.id");
        assertTrue(orders.get(orderId).expiresAt() != null);
        assertEquals("1", redis.opsForValue().get(stockKey));
        mvc.perform(get("/api/flashsales/" + scheduled.id())
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sold").value(1))
                .andExpect(jsonPath("$.remaining").value(1))
                .andExpect(jsonPath("$.progressBp").value(5000))
                .andExpect(jsonPath("$.activeOrders").value(1));

        register("lifeadmin");
        jdbc.update("UPDATE acct_users SET role = 'ADMIN' WHERE username = 'lifeadmin'");
        String admin = login("lifeadmin");
        mvc.perform(get("/api/admin/flashsales").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
        mvc.perform(get("/api/admin/flashsales/" + scheduled.id())
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(scheduled.id()));
        mvc.perform(get("/api/admin/flashsales")
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isForbidden());

        redis.opsForValue().set(stockKey, "999");
        mvc.perform(post("/api/admin/flashsales/" + scheduled.id() + "/reconcile")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.repaired").value(true))
                .andExpect(jsonPath("$.redisBefore").value(999))
                .andExpect(jsonPath("$.dbRemaining").value(1));
        assertEquals("1", redis.opsForValue().get(stockKey));
        redis.opsForValue().set(stockKey, "0");
        mvc.perform(post("/api/admin/flashsales/" + scheduled.id() + "/rebuild-cache")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.remaining").value(1));
        assertEquals("1", redis.opsForValue().get(stockKey));

        jdbc.update("UPDATE ord_orders SET expires_at = ? WHERE id = ?",
                now.minusSeconds(1), orderId);
        assertTrue(orders.closeExpired(15, 100) >= 1);
        assertEquals(OrderStatus.CLOSED, orders.get(orderId).status());
        releaseService.runOnce();
        ActivityStats released = flashSales.stats(scheduled.id());
        assertEquals(0, released.activity().sold());
        assertEquals(0, released.activeOrders());
        assertEquals(1, released.releasedCount());
        assertEquals(1, released.timeoutReleasedCount());

        jdbc.update("UPDATE fs_activities SET ends_at = ? WHERE id = ?",
                now.minusSeconds(1), scheduled.id());
        assertTrue(flashSales.endDue() >= 1);
        assertEquals("ENDED", flashSales.get(scheduled.id()).status());
        assertEquals("ENDED", flashSales.stats(scheduled.id()).effectiveStatus());
        assertTrue(redis.opsForValue().get(stockKey) == null);
    }

    @Test
    void flashSaleAdminEditAndEarlyEnd() throws Exception {
        LocalDateTime now = LocalDateTime.now(clock);
        Product pack = products.create("edit-pack", "编辑秒杀包", 100, 100);
        Activity activity = flashSales.create(pack.id(), "待编辑活动", 5000, 3, 1,
                now.minusMinutes(1), now.plusHours(1));
        register("edituser");
        register("editadmin");
        jdbc.update("UPDATE acct_users SET role = 'ADMIN' WHERE username = 'editadmin'");
        String admin = login("editadmin");
        String user = login("edituser");
        purchase("/api/flashsales/" + activity.id() + "/orders", user, "edit-f-1");

        mvc.perform(patch("/api/admin/flashsales/" + activity.id())
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"改名活动","discountBp":6000,"quota":5}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("改名活动"))
                .andExpect(jsonPath("$.quota").value(5))
                .andExpect(jsonPath("$.sold").value(1))
                .andExpect(jsonPath("$.remaining").value(4))
                .andExpect(jsonPath("$.discountBp").value(6000));
        mvc.perform(patch("/api/admin/flashsales/" + activity.id())
                        .header("Authorization", "Bearer " + user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/admin/flashsales/" + activity.id())
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quota\":0}"))
                .andExpect(status().isUnprocessableEntity());

        mvc.perform(post("/api/admin/flashsales/" + activity.id() + "/end")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ENDED"))
                .andExpect(jsonPath("$.effectiveStatus").value("ENDED"));
        assertTrue(redis.opsForValue().get("bf:fs:{" + activity.id() + "}:stock") == null);
        mvc.perform(post("/api/flashsales/" + activity.id() + "/orders")
                        .header("Authorization", "Bearer " + user)
                        .header("Idempotency-Key", "edit-f-2"))
                .andExpect(status().isConflict());
    }

    private String login(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\"}";
        String response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    @Test
    void reconcileRebuildsStockAndUserQuotaKeysFromDatabase() throws Exception {
        String alice = register("recusalice");
        String bob = register("recusbob");
        long aliceId = users.findByUsername("recusalice").id();
        long bobId = users.findByUsername("recusbob").id();
        LocalDateTime now = LocalDateTime.now(clock);
        Product pack = products.create("reconcile-pack", "对账商品", 100, 100);
        Activity activity = flashSales.create(pack.id(), "对账秒杀", 0, 5, 1,
                now.minusMinutes(1), now.plusHours(1));
        String first = purchase("/api/flashsales/" + activity.id() + "/orders", alice, "rec-1");
        assertTrue(number(first, "$.id") > 0);

        String stockKey = "bf:fs:{" + activity.id() + "}:stock";
        String aliceKey = "bf:fs:{" + activity.id() + "}:user:" + aliceId;
        String bobKey = "bf:fs:{" + activity.id() + "}:user:" + bobId;
        String staleKey = "bf:fs:{" + activity.id() + "}:user:999999";
        redis.opsForValue().set(stockKey, "99", Duration.ofMinutes(5));
        redis.opsForValue().set(aliceKey, "0", Duration.ofMinutes(5));
        redis.opsForValue().set(bobKey, "1", Duration.ofMinutes(5));
        redis.opsForValue().set(staleKey, "2", Duration.ofMinutes(5));

        assertTrue(flashSales.reconcileActivity(activity.id()).repaired());
        assertEquals("4", redis.opsForValue().get(stockKey));
        assertEquals("1", redis.opsForValue().get(aliceKey));
        assertNull(redis.opsForValue().get(bobKey));
        assertNull(redis.opsForValue().get(staleKey));

        purchase("/api/flashsales/" + activity.id() + "/orders", bob, "rec-2");
        mvc.perform(post("/api/flashsales/" + activity.id() + "/orders")
                        .header("Authorization", "Bearer " + bob)
                        .header("Idempotency-Key", "rec-3"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("LIMIT_REACHED"));
        assertEquals(2, flashSales.get(activity.id()).sold());
        assertFalse(flashSales.reconcileActivity(activity.id()).repaired());
        assertEquals("3", redis.opsForValue().get(stockKey));
        assertEquals("1", redis.opsForValue().get(aliceKey));
        assertEquals("1", redis.opsForValue().get(bobKey));
    }

    private QuotaService.UsageCommand usage(String reservationNo, long prompt, long completion) {
        return new QuotaService.UsageCommand(reservationNo, "SUCCESS", prompt, completion,
                0, 0, 0, 1, 0, 0, "chat", LocalDateTime.now(clock), null, null);
    }

    private String purchase(String path, String token, String idempotencyKey) throws Exception {
        return mvc.perform(post(path)
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", idempotencyKey))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String register(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\","
                + "\"displayName\":\"" + username + "\"}";
        String response = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
    }

    private static long number(String json, String path) {
        return ((Number) JsonPath.read(json, path)).longValue();
    }
}
