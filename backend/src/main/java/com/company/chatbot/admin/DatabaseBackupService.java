package com.company.chatbot.admin;

import com.company.chatbot.config.AppProperties;
import com.company.chatbot.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.concurrent.Semaphore;

/**
 * Online, transactionally consistent backup of the H2 database as a gzip-compressed SQL script (H2 {@code SCRIPT}).
 * The script recreates schema and data (including Flyway's history) and is restored with H2 {@code RUNSCRIPT} into an
 * empty database; see README "Backups and restore".
 *
 * <p>Backups contain user conversations, so: the dump is written to an owner-only temporary file, streamed to the
 * caller and always deleted; only size and timing are logged, never contents; one backup runs at a time, with a
 * minimum interval between backups.</p>
 */
@Service
public class DatabaseBackupService {

    private static final Logger log = LoggerFactory.getLogger(DatabaseBackupService.class);

    private final DataSource dataSource;
    private final AppProperties properties;
    private final Clock clock;
    private final Semaphore running = new Semaphore(1);
    private volatile Instant lastStarted = Instant.EPOCH;

    @Autowired
    public DatabaseBackupService(DataSource dataSource, AppProperties properties) {
        this(dataSource, properties, Clock.systemUTC());
    }

    DatabaseBackupService(DataSource dataSource, AppProperties properties, Clock clock) {
        this.dataSource = dataSource;
        this.properties = properties;
        this.clock = clock;
    }

    /** A finished dump on local disk; the caller must {@link #close()} it (deletes the file). */
    public record BackupFile(Path path, long bytes, String sha256, Instant createdAt, long durationMs) implements AutoCloseable {
        @Override
        public void close() {
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                log.warn("Could not delete temporary backup file: {}", e.getClass().getSimpleName());
            }
        }
    }

    public BackupFile createBackup() {
        if (!running.tryAcquire()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "BACKUP_IN_PROGRESS", "A backup is already running");
        }
        try {
            Instant now = clock.instant();
            Instant next = lastStarted.plusSeconds(Math.max(0, properties.getBackup().getMinIntervalSeconds()));
            if (now.isBefore(next)) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "BACKUP_TOO_FREQUENT",
                        "Backups are limited to one every " + properties.getBackup().getMinIntervalSeconds() + " seconds");
            }
            lastStarted = now;
            return dump(now);
        } finally {
            running.release();
        }
    }

    private BackupFile dump(Instant now) {
        long start = System.nanoTime();
        Path file = null;
        try {
            file = createPrivateTempFile();
            try (Connection c = dataSource.getConnection()) {
                if (!c.getMetaData().getURL().startsWith("jdbc:h2:")) {
                    throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "BACKUP_UNSUPPORTED", "Backups are only supported for H2");
                }
                boolean autoCommit = c.getAutoCommit();
                int isolation = c.getTransactionIsolation();
                // One read-only snapshot transaction: every table is dumped as of the same instant.
                c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
                c.setAutoCommit(false);
                try (Statement s = c.createStatement()) {
                    s.execute("SCRIPT DROP TO '" + file.toAbsolutePath().toString().replace("'", "''") + "' COMPRESSION GZIP");
                    c.commit();
                } finally {
                    c.setAutoCommit(autoCommit);
                    c.setTransactionIsolation(isolation);
                }
            }
            long bytes = Files.size(file);
            String sha256 = sha256(file);
            long ms = (System.nanoTime() - start) / 1_000_000;
            log.info("Database backup created: {} bytes in {} ms", bytes, ms);
            return new BackupFile(file, bytes, sha256, now, ms);
        } catch (ApiException e) {
            deleteQuietly(file);
            throw e;
        } catch (SQLException | IOException | RuntimeException e) {
            deleteQuietly(file);
            // Never include driver messages: they can quote SQL or file paths.
            log.error("Database backup failed: {}", e.getClass().getSimpleName());
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "BACKUP_FAILED", "The backup could not be created");
        }
    }

    static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path createPrivateTempFile() throws IOException {
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return Files.createTempFile("chatbot-backup-", ".sql.gz",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        return Files.createTempFile("chatbot-backup-", ".sql.gz");
    }

    private static void deleteQuietly(Path file) {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // best effort; the file is in the temporary directory
            }
        }
    }
}
