package com.bookfriend.gateway.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * admin 查询依赖收敛: admin may only run SQL against its own tables. Any aggregate or list query
 * touching another domain must live behind that domain's own mapper and read port, so admin never
 * grows a cross-domain read model again.
 */
class AdminMapperBoundaryTest {

    /** Tables owned by the admin domain itself. Extend only for a genuinely new admin-owned table. */
    private static final Set<String> ADMIN_OWNED_TABLES = Set.of("ops_approvals");

    private static final Pattern TABLE_REFERENCE =
            Pattern.compile("(?i)\\b(?:from|join|into|update)\\s+([a-z_][a-z0-9_]*)");

    private static final Pattern XML_COMMENT = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern XML_TAG = Pattern.compile("<[^>]+>");
    /** {@code FOR UPDATE} is a row lock, not an UPDATE statement. */
    private static final Pattern FOR_UPDATE = Pattern.compile("(?i)\\bfor\\s+update\\b");

    @Test
    void adminMappersOnlyReferenceAdminOwnedTables() throws IOException {
        Path dir = adminMapperDirectory();
        List<String> violations = new ArrayList<>();
        List<String> scanned = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".xml")).toList()) {
                scanned.add(file.getFileName().toString());
                String sql = FOR_UPDATE
                        .matcher(XML_TAG.matcher(XML_COMMENT
                                        .matcher(Files.readString(file, StandardCharsets.UTF_8))
                                        .replaceAll(""))
                                .replaceAll(" "))
                        .replaceAll(" ");
                Matcher matcher = TABLE_REFERENCE.matcher(sql);
                while (matcher.find()) {
                    String table = matcher.group(1).toLowerCase(Locale.ROOT);
                    if (!ADMIN_OWNED_TABLES.contains(table)) {
                        violations.add(file.getFileName() + " -> " + table);
                    }
                }
            }
        }
        assertThat(scanned).as("expected admin mapper XMLs on the classpath").isNotEmpty();
        assertThat(violations)
                .as(
                        "admin mapper SQL must stay within admin-owned tables; move cross-domain queries to a domain read port")
                .isEmpty();
    }

    private static Path adminMapperDirectory() {
        try {
            return Path.of(AdminMapperBoundaryTest.class
                    .getClassLoader()
                    .getResource("mapper/admin")
                    .toURI());
        } catch (Exception e) {
            throw new IllegalStateException("mapper/admin resource directory is missing", e);
        }
    }
}
