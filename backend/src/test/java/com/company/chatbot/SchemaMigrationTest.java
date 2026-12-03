package com.company.chatbot;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.CoreMigrationType;
import org.flywaydb.core.api.output.MigrateResult;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Flyway baseline (Phase 0). The Spring context here lets Hibernate generate the schema from the entities
 * (ddl-auto=create, Flyway off), which is then compared with the schema the V1 migration builds.
 */
@DataJpaTest(properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create",
        "spring.datasource.url=jdbc:h2:mem:hibernate-generated;DB_CLOSE_DELAY=-1"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class SchemaMigrationTest {

    @Autowired
    DataSource hibernateGenerated;

    @TempDir
    Path tmp;

    /** Same settings as spring.flyway.* in application.yml. */
    static Flyway flyway(DataSource ds) {
        return Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .baselineOnMigrate(true).baselineVersion("1").cleanDisabled(true).load();
    }

    static JdbcDataSource h2(String url) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(url);
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Test
    void v1MigrationMatchesTheSchemaHibernateDerivesFromTheEntities() throws Exception {
        JdbcDataSource fresh = h2("jdbc:h2:mem:flyway-v1-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        flyway(fresh).migrate();

        List<String> expected;
        List<String> actual;
        try (Connection h = hibernateGenerated.getConnection(); Connection f = fresh.getConnection()) {
            expected = DbFingerprint.schema(h);
            actual = DbFingerprint.schema(f);
        }
        // Sanity: the comparison really covers columns, enum values, primary keys and indexes of all four tables.
        assertThat(expected).anyMatch(s -> s.startsWith("ENUM USAGE_RECORD.STATUS"))
                .anyMatch(s -> s.startsWith("INDEX IDX_USAGE_USER_TIME"))
                .anyMatch(s -> s.startsWith("PK KNOWLEDGE_CHUNK(ID)"))
                .anyMatch(s -> s.startsWith("COL KNOWLEDGE_CHUNK.EMBEDDING BINARY LARGE OBJECT"))
                .anyMatch(s -> s.startsWith("INDEX UK_APP_USER_EMAIL UNIQUE INDEX APP_USER(EMAIL)"))
                .anyMatch(s -> s.startsWith("COL USER_SESSION.TOKEN_HASH"));
        assertThat(actual).containsExactlyElementsOf(expected);
    }

    @Test
    void emptyDatabaseRunsAllMigrations() {
        JdbcDataSource fresh = h2("jdbc:h2:mem:flyway-empty-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        MigrateResult result = flyway(fresh).migrate();

        assertThat(result.migrationsExecuted).isEqualTo(4);
        MigrationInfo current = flyway(fresh).info().current();
        assertThat(current.getVersion().getVersion()).isEqualTo("4");
        assertThat(current.getType()).isEqualTo(CoreMigrationType.SQL);
    }

    /**
     * A production-like database whose schema predates Flyway: baselined at v1 (V1 SQL is not executed), later
     * migrations (V2+, additive) are applied, and the existing data is untouched.
     */
    @Test
    void preFlywayDatabaseIsBaselinedWithoutTouchingData() throws Exception {
        JdbcDataSource legacy = h2("jdbc:h2:file:" + tmp.resolve("legacy").toAbsolutePath());
        try (Connection c = legacy.getConnection(); Statement s = c.createStatement()) {
            // Schema exactly as Hibernate's ddl-auto=update created it in production (V1 is a copy of that dump).
            s.execute("RUNSCRIPT FROM 'classpath:db/migration/V1__baseline_schema.sql'");
            seed(c);
        }
        Map<String, DbFingerprint.TableState> before;
        try (Connection c = legacy.getConnection()) {
            before = DbFingerprint.tables(c, DbFingerprint.APP_TABLES);
        }

        MigrateResult result = flyway(legacy).migrate();

        assertThat(result.migrationsExecuted).isEqualTo(3);   // V2, V3 and V4
        assertThat(flyway(legacy).info().applied()).extracting(i -> i.getType().name() + ":" + i.getVersion().getVersion())
                .containsExactly("BASELINE:1", "SQL:2", "SQL:3", "SQL:4");
        try (Connection c = legacy.getConnection()) {
            assertThat(DbFingerprint.tables(c, DbFingerprint.APP_TABLES)).isEqualTo(before);
            assertThat(before.get("KNOWLEDGE_CHUNK").rows()).isEqualTo(2);
            // V3's new columns exist on the existing usage row and are NULL (verification did not exist then)
            try (Statement s = c.createStatement(); java.sql.ResultSet r = s.executeQuery(
                    "SELECT VERIFICATION_STATUS, CLAIMS_TOTAL, CLAIMS_SUPPORTED, CLAIMS_FLAGGED FROM USAGE_RECORD")) {
                assertThat(r.next()).isTrue();
                for (int i = 1; i <= 4; i++) {
                    assertThat(r.getObject(i)).isNull();
                }
            }
        }
        // Idempotent: a second start migrates nothing and still validates.
        assertThat(flyway(legacy).migrate().migrationsExecuted).isZero();
        flyway(legacy).validate();
    }

    private static void seed(Connection c) throws Exception {
        try (Statement s = c.createStatement()) {
            s.execute("INSERT INTO CONVERSATION(ID, CREATED_AT, TITLE, UPDATED_AT, USER_ID) VALUES ('conv-1', CURRENT_TIMESTAMP, 'Leave', CURRENT_TIMESTAMP, 'user-1')");
            s.execute("INSERT INTO CHAT_MESSAGE(CONTENT, CONVERSATION_ID, CREATED_AT, ROLE, STATUS) VALUES ('How many leave days?', 'conv-1', CURRENT_TIMESTAMP, 'USER', 'SUCCESS')");
            s.execute("INSERT INTO USAGE_RECORD(CHUNKS_DEDUPLICATED, CHUNKS_DROPPED_FOR_BUDGET, CHUNKS_RETRIEVED, CHUNKS_USED, CONTEXT_TOKENS,"
                    + " CREATED_AT, ESTIMATED_COST, ESTIMATED_INPUT_TOKENS, HISTORY_MESSAGES_DROPPED, HISTORY_MESSAGES_SUMMARIZED,"
                    + " HISTORY_MESSAGES_USED, HISTORY_TOKENS, INPUT_TOKENS, LATENCY_MS, MAX_OUTPUT_TOKENS, OUTPUT_TOKENS, QUESTION_TOKENS,"
                    + " REQUEST_ID, STATUS, SYSTEM_TOKENS, TOTAL_TOKENS, USAGE_SOURCE, USER_ID)"
                    + " VALUES (0,0,3,2,120, CURRENT_TIMESTAMP, 0.00042, 300, 0,0,0,0, 310, 900, 500, 40, 12, 'req-1', 'SUCCESS', 150, 350, 'ACTUAL', 'user-1')");
        }
        try (PreparedStatement p = c.prepareStatement("INSERT INTO KNOWLEDGE_CHUNK(ID, CHUNK_INDEX, CONTENT, CREATED_AT, DOCUMENT_TITLE, EMBEDDING,"
                + " EMBEDDING_MODEL, FILE_HASH, SECTION, SOURCE_FILE, TOKEN_COUNT) VALUES (?, ?, ?, ?, 'Leave Policy', ?, 'all-MiniLM-L6-v2', 'h1', 'Annual Leave', 'Leave_Policy.txt', 12)")) {
            for (int i = 0; i < 2; i++) {
                byte[] embedding = new byte[384 * 4];
                for (int b = 0; b < embedding.length; b++) {
                    embedding[b] = (byte) (b * 31 + i);
                }
                p.setString(1, "chunk-" + i);
                p.setInt(2, i);
                p.setString(3, "Annual Leave: 18 days " + i);
                p.setObject(4, OffsetDateTime.now());
                p.setBytes(5, embedding);
                p.executeUpdate();
            }
        }
    }
}
