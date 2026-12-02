package com.company.chatbot.admin;

import com.company.chatbot.config.AppProperties;
import com.company.chatbot.web.AdminGuard;
import com.company.chatbot.web.ApiException;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit tests of the backup service: throttling, kill switch, file life cycle. */
class DatabaseBackupServiceTest {

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-02T10:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    JdbcDataSource ds;
    AppProperties props;
    MutableClock clock;
    DatabaseBackupService service;

    @BeforeEach
    void setUp() {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:backup-unit-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        props = new AppProperties();
        props.getBackup().setMinIntervalSeconds(30);
        clock = new MutableClock();
        service = new DatabaseBackupService(ds, props, clock);
    }

    @Test
    void enforcesMinimumIntervalBetweenBackups() {
        try (DatabaseBackupService.BackupFile first = service.createBackup()) {
            assertThat(first.bytes()).isPositive();
            assertThat(first.sha256()).hasSize(64);
        }
        clock.now = clock.now.plus(Duration.ofSeconds(29));
        assertThatThrownBy(service::createBackup).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getCode()).isEqualTo("BACKUP_TOO_FREQUENT"));
        clock.now = clock.now.plus(Duration.ofSeconds(2));
        try (DatabaseBackupService.BackupFile second = service.createBackup()) {
            assertThat(second.bytes()).isPositive();
        }
    }

    @Test
    void closingTheBackupDeletesTheTemporaryFile() {
        DatabaseBackupService.BackupFile f = service.createBackup();
        assertThat(Files.exists(f.path())).isTrue();
        f.close();
        assertThat(Files.exists(f.path())).isFalse();
    }

    @Test
    void failureIsReportedWithoutDriverDetailsAndLeavesNoFile() throws Exception {
        JdbcDataSource closed = new JdbcDataSource();
        closed.setURL("jdbc:h2:mem:does-not-exist-" + UUID.randomUUID() + ";IFEXISTS=TRUE");
        DatabaseBackupService broken = new DatabaseBackupService(closed, props, clock);
        long before = dumps();
        assertThatThrownBy(broken::createBackup).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getCode()).isEqualTo("BACKUP_FAILED");
            assertThat(e.getMessage()).isEqualTo("The backup could not be created");
        });
        assertThat(dumps()).isEqualTo(before);
    }

    @Test
    void killSwitchHidesTheEndpoint() {
        props.getBackup().setEnabled(false);
        props.setAdminToken("configured-token");
        BackupController controller = new BackupController(service, new AdminGuard(props), props);
        assertThatThrownBy(() -> controller.backup("configured-token")).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getCode()).isEqualTo("NOT_FOUND"));
    }

    private static long dumps() throws Exception {
        try (var files = Files.list(java.nio.file.Path.of(System.getProperty("java.io.tmpdir")))) {
            return files.filter(p -> p.getFileName().toString().startsWith("chatbot-backup-")).count();
        }
    }
}
