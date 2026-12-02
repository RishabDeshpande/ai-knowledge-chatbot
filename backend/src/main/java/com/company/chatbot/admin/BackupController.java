package com.company.chatbot.admin;

import com.company.chatbot.config.AppProperties;
import com.company.chatbot.web.AdminGuard;
import com.company.chatbot.web.ApiException;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * {@code POST /api/admin/backup}: downloads a consistent, gzip-compressed SQL backup of the whole database.
 * Unlike the other admin endpoints this one is never open: it is refused unless ADMIN_TOKEN is configured,
 * because the dump contains every user's conversations.
 */
@RestController
@RequestMapping("/api/admin")
public class BackupController {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss'Z'").withZone(ZoneOffset.UTC);
    static final MediaType GZIP = MediaType.parseMediaType("application/gzip");

    private final DatabaseBackupService backups;
    private final AdminGuard adminGuard;
    private final AppProperties properties;

    public BackupController(DatabaseBackupService backups, AdminGuard adminGuard, AppProperties properties) {
        this.backups = backups;
        this.adminGuard = adminGuard;
        this.properties = properties;
    }

    @PostMapping("/backup")
    public ResponseEntity<Resource> backup(@RequestHeader(value = "X-Admin-Token", required = false) String token) throws IOException {
        if (!properties.getBackup().isEnabled()) {
            throw ApiException.notFound("Backup endpoint");
        }
        if (!adminGuard.enabled()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "BACKUP_REQUIRES_ADMIN_TOKEN",
                    "Backups are disabled until ADMIN_TOKEN is configured");
        }
        adminGuard.check(token);

        DatabaseBackupService.BackupFile file = backups.createBackup();
        InputStream in;
        try {
            in = new FilterInputStream(Files.newInputStream(file.path())) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        file.close();
                    }
                }
            };
        } catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
        return ResponseEntity.ok()
                .contentType(GZIP)
                .contentLength(file.bytes())
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("chatbot-backup-" + STAMP.format(file.createdAt()) + ".sql.gz").build().toString())
                .header("X-Backup-Format", "h2-script-gzip")
                .header("X-Backup-SHA256", file.sha256())
                .body(new InputStreamResource(in));
    }
}
