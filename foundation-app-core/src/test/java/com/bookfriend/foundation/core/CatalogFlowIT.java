package com.bookfriend.foundation.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bookfriend.foundation.catalog.service.ProductService;
import com.bookfriend.foundation.core.catalog.CatalogCache;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class CatalogFlowIT {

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
    private ProductService products;

    @Autowired
    private CatalogCache catalogCache;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void catalogLifecycle() throws Exception {
        String alice = register("alice");
        String bob = register("bob");

        byte[] content = "第一章\n内容".getBytes(StandardCharsets.UTF_8);
        String first = upload(alice, content);
        long bookId = ((Number) JsonPath.read(first, "$.id")).longValue();
        String fingerprint = jdbc.queryForObject(
                "SELECT fingerprint FROM cat_books WHERE id = ?", String.class, bookId);
        assertEquals(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(content)), fingerprint);
        long uploadId = jdbc.queryForObject(
                "SELECT upload_id FROM cat_books WHERE id = ?", Long.class, bookId);

        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO cat_books (owner_user_id, title, source, upload_id, status, created_at)
                VALUES (?, 'dup', 'upload', ?, 'REGISTERED', NOW(3))
                """, 1L, uploadId));

        String second = upload(alice, content);
        assertEquals(bookId, ((Number) JsonPath.read(second, "$.id")).longValue());

        mvc.perform(get("/api/catalog/books").header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(bookId));

        mvc.perform(get("/api/catalog/books").header("Authorization", "Bearer " + bob))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        mvc.perform(get("/api/catalog/books/" + bookId).header("Authorization", "Bearer " + bob))
                .andExpect(status().isNotFound());

        mvc.perform(get("/api/catalog/books/" + bookId).header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("douluo"));

        MockMultipartFile empty = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);
        mvc.perform(multipart("/api/catalog/books").file(empty)
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isBadRequest());

        products.create("pack-1", "体验包", 1000, 100);
        catalogCache.evictActiveProducts();
        mvc.perform(get("/api/catalog/products").header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].sku").value("pack-1"));

        mvc.perform(post("/api/admin/products")
                        .header("Authorization", "Bearer " + alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sku":"pack-2","name":"进阶包","tokenAmount":5000,"priceCents":500}
                                """))
                .andExpect(status().isForbidden());
    }

    @Test
    void productAdminLifecycle() throws Exception {
        String alice = register("produser");
        register("prodadmin");
        jdbc.update("UPDATE acct_users SET role = 'ADMIN' WHERE username = 'prodadmin'");
        String admin = login("prodadmin");

        String created = mvc.perform(post("/api/admin/products")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sku":"admin-pack","name":"管理包","tokenAmount":2000,"priceCents":200}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long productId = ((Number) JsonPath.read(created, "$.id")).longValue();

        mvc.perform(patch("/api/admin/products/" + productId)
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"新管理包\",\"priceCents\":222}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("新管理包"))
                .andExpect(jsonPath("$.priceCents").value(222));

        String activeList = mvc.perform(get("/api/catalog/products")
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Object> matches = JsonPath.read(activeList, "$[?(@.sku == 'admin-pack')]");
        assertEquals(1, matches.size());

        mvc.perform(get("/api/catalog/products/" + productId)
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("新管理包"))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        String adminList = mvc.perform(get("/api/admin/products")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Object> adminMatches = JsonPath.read(adminList,
                "$[?(@.sku == 'admin-pack')]");
        assertEquals(1, adminMatches.size());

        mvc.perform(get("/api/admin/products")
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/admin/products/" + productId)
                        .header("Authorization", "Bearer " + alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"INACTIVE\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(patch("/api/admin/products/" + productId)
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"INACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("INACTIVE"));

        mvc.perform(get("/api/catalog/products/" + productId)
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isNotFound());
        String afterDeactivate = mvc.perform(get("/api/catalog/products")
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Object> remaining = JsonPath.read(afterDeactivate,
                "$[?(@.sku == 'admin-pack')]");
        assertTrue(remaining.isEmpty());
    }

    private String login(String username) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"Password123\"}";
        String response = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(response, "$.accessToken");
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

    private String upload(String token, byte[] content) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "douluo.txt", "text/plain", content);
        return perform(multipart("/api/catalog/books").file(file)
                .header("Authorization", "Bearer " + token));
    }

    private String perform(RequestBuilder request) throws Exception {
        return mvc.perform(request)
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }
}
