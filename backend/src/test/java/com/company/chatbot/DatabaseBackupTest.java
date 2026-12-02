package com.company.chatbot;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** POST /api/admin/backup with an admin token configured: authorization, integrity, restore round trip, no data in logs. */
@TestPropertySource(properties = {"app.admin-token=" + DatabaseBackupTest.TOKEN, "app.backup.min-interval-seconds=0"})
@ExtendWith(OutputCaptureExtension.class)
class DatabaseBackupTest extends AbstractIntegrationTest {

    static final String TOKEN = "backup-test-admin-token-7f3a9c";

    @Autowired
    DataSource dataSource;

    @TempDir
    Path tmp;

    private MockHttpServletResponse backup(String token) throws Exception {
        var req = post("/api/admin/backup");
        if (token != null) {
            req = req.header("X-Admin-Token", token);
        }
        return mvc.perform(req).andReturn().getResponse();
    }

    @Test
    void refusesMissingOrWrongToken() throws Exception {
        for (String token : new String[]{null, "", "wrong-token", TOKEN + "x", TOKEN.substring(1)}) {
            MockHttpServletResponse r = backup(token);
            assertThat(r.getStatus()).as("token %s", token).isEqualTo(403);
            assertThat(r.getContentType()).startsWith("application/json");
            assertThat(json.readTree(r.getContentAsString()).path("error").asText()).isEqualTo("FORBIDDEN");
        }
    }

    @Test
    void isNotReachableWithGet() throws Exception {
        assertThat(mvc.perform(get("/api/admin/backup").header("X-Admin-Token", TOKEN)).andReturn().getResponse().getStatus())
                .isEqualTo(405);
    }

    @Test
    void validTokenReturnsCompressedNonCacheableDumpWithMatchingChecksum() throws Exception {
        MockHttpServletResponse r = backup(TOKEN);

        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getContentType()).isEqualTo("application/gzip");
        assertThat(r.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(r.getHeader("Content-Disposition")).startsWith("attachment;").contains("chatbot-backup-").endsWith(".sql.gz\"");
        assertThat(r.getHeader("X-Backup-Format")).isEqualTo("h2-script-gzip");
        byte[] body = r.getContentAsByteArray();
        assertThat(body.length).isEqualTo(Integer.parseInt(r.getHeader("Content-Length")));
        assertThat(r.getHeader("X-Backup-SHA256")).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)));
        String sql = new String(new GZIPInputStream(new ByteArrayInputStream(body)).readAllBytes(), StandardCharsets.UTF_8);
        // MEMORY tables in this in-memory test database, CACHED in the file database used in production.
        assertThat(sql).containsPattern("CREATE (CACHED|MEMORY) TABLE \"PUBLIC\"\\.\"USAGE_RECORD\"")
                .contains("\"KNOWLEDGE_CHUNK\"", "\"CHAT_MESSAGE\"", "\"CONVERSATION\"", "\"flyway_schema_history\"");
    }

    @Test
    void backupRestoresToAnIdenticalDatabase() throws Exception {
        String user = newUser();
        chat(user, null, "How many annual leave days do I get?");
        chat(user, null, "What is the CEO salary?");

        MockHttpServletResponse r = backup(TOKEN);
        assertThat(r.getStatus()).isEqualTo(200);
        Path dump = tmp.resolve("backup.sql.gz");
        Files.write(dump, r.getContentAsByteArray());

        List<String> tables = new ArrayList<>(DbFingerprint.APP_TABLES);
        tables.add("flyway_schema_history");
        Map<String, DbFingerprint.TableState> live;
        try (Connection c = dataSource.getConnection()) {
            live = DbFingerprint.tables(c, tables);
        }
        JdbcDataSource restored = new JdbcDataSource();
        restored.setURL("jdbc:h2:file:" + tmp.resolve("restored").toAbsolutePath());
        restored.setUser("sa");
        restored.setPassword("");
        try (Connection c = restored.getConnection(); Statement s = c.createStatement()) {
            s.execute("RUNSCRIPT FROM '" + dump.toAbsolutePath().toString().replace("'", "''") + "' COMPRESSION GZIP");
            assertThat(DbFingerprint.tables(c, tables)).isEqualTo(live);
            assertThat(DbFingerprint.schema(c)).isEqualTo(schemaOfLiveDatabase());
        }
        assertThat(live.get("KNOWLEDGE_CHUNK").rows()).isPositive();
        assertThat(live.get("CHAT_MESSAGE").rows()).isGreaterThanOrEqualTo(4);
    }

    @Test
    void neverLogsDatabaseContents(CapturedOutput output) throws Exception {
        String marker = "BackupSecretMarker" + UUID.randomUUID().toString().replace("-", "");
        chat(newUser(), null, "Is " + marker + " covered by the travel policy?");
        int from = output.getAll().length();

        MockHttpServletResponse r = backup(TOKEN);
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(new String(new GZIPInputStream(new ByteArrayInputStream(r.getContentAsByteArray())).readAllBytes(),
                StandardCharsets.UTF_8)).contains(marker);   // it really is in the dump...

        String logged = output.getAll().substring(from);
        assertThat(logged).contains("Database backup created:");
        assertThat(logged).doesNotContain(marker, "INSERT INTO", "CREATE MEMORY TABLE", "CREATE CACHED TABLE", "chatbot-backup-", TOKEN);   // ...but never in logs
    }

    @Test
    void temporaryDumpFilesAreDeletedAfterStreaming() throws Exception {
        Path tmpDir = Path.of(System.getProperty("java.io.tmpdir"));
        long before = countDumps(tmpDir);
        for (int i = 0; i < 3; i++) {
            assertThat(backup(TOKEN).getStatus()).isEqualTo(200);
        }
        assertThat(countDumps(tmpDir)).isEqualTo(before);
    }

    private List<String> schemaOfLiveDatabase() throws Exception {
        try (Connection c = dataSource.getConnection()) {
            return DbFingerprint.schema(c);
        }
    }

    private static long countDumps(Path dir) throws Exception {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().startsWith("chatbot-backup-")).count();
        }
    }
}
