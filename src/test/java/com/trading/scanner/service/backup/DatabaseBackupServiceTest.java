package com.trading.scanner.service.backup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseBackupServiceTest {

    @Test
    @DisplayName("GIVEN 15 backup files WHEN purgeOldBackups THEN retains only 10 newest files")
    void testPurgeOldBackupsRetainsTop10(@TempDir Path tempDir) throws IOException, InterruptedException {
        DatabaseBackupService service = new DatabaseBackupService();
        ReflectionTestUtils.setField(service, "retentionFiles", 10);
        ReflectionTestUtils.setField(service, "backupDirectory", tempDir.toString());

        // Create 15 dummy dump files with spaced modification timestamps
        for (int i = 1; i <= 15; i++) {
            Path file = tempDir.resolve("mithron_prod_2026-10-" + String.format("%02d", i) + ".dump");
            Files.writeString(file, "dummy dump content " + i);
            File f = file.toFile();
            f.setLastModified(System.currentTimeMillis() - ((16 - i) * 100_000L));
        }

        File[] initialFiles = tempDir.toFile().listFiles((dir, name) -> name.endsWith(".dump"));
        assertNotNull(initialFiles);
        assertEquals(15, initialFiles.length);

        int purgedCount = service.purgeOldBackups(tempDir);
        assertEquals(5, purgedCount);

        File[] remainingFiles = tempDir.toFile().listFiles((dir, name) -> name.endsWith(".dump"));
        assertNotNull(remainingFiles);
        assertEquals(10, remainingFiles.length);
    }

    @Test
    @DisplayName("GIVEN 12 database and 12 swing dumps WHEN purged THEN each kind keeps its own 10 newest")
    void swingAndDatabaseDumpsAreRetainedSeparately(@TempDir Path tempDir) throws IOException {
        DatabaseBackupService service = new DatabaseBackupService();
        ReflectionTestUtils.setField(service, "retentionFiles", 10);
        for (int i = 1; i <= 12; i++) {
            Path db = tempDir.resolve("mithron_prod_2026-10-" + String.format("%02d", i) + ".dump");
            Path sw = tempDir.resolve(DatabaseBackupService.swingBackupFileName("mithron_prod", "2026-10-" + String.format("%02d", i)));
            Files.writeString(db, "d");
            Files.writeString(sw, "s");
            db.toFile().setLastModified(System.currentTimeMillis() - (13 - i) * 100_000L);
            sw.toFile().setLastModified(System.currentTimeMillis() - (13 - i) * 100_000L);
        }
        assertEquals(4, service.purgeOldBackups(tempDir));
        assertEquals(10, tempDir.toFile().listFiles((d, n) -> n.endsWith(".dump") && DatabaseBackupService.isSwingDump(n)).length);
        assertEquals(10, tempDir.toFile().listFiles((d, n) -> n.endsWith(".dump") && !DatabaseBackupService.isSwingDump(n)).length);
        assertFalse(Files.exists(tempDir.resolve("mithron_prod_swing_2026-10-01.dump")));
        assertFalse(Files.exists(tempDir.resolve("mithron_prod_2026-10-02.dump")));
    }

    @Test
    void theSwingDumpHasItsOwnName() {
        assertEquals("mithron_prod_swing_2026-11-29.dump", DatabaseBackupService.swingBackupFileName("mithron_prod", "2026-11-29"));
        assertTrue(DatabaseBackupService.isSwingDump("mithron_prod_swing_2026-11-29.dump"));
        assertFalse(DatabaseBackupService.isSwingDump("mithron_prod_2026-11-29.dump"));
    }

    @Test
    @DisplayName("GIVEN non-existent backup directory WHEN createBackup called THEN directory is auto-created")
    void testBackupDirectoryAutoCreation(@TempDir Path tempDir) {
        Path nonExistent = tempDir.resolve("auto_created_backups");
        assertFalse(Files.exists(nonExistent));

        DatabaseBackupService service = new DatabaseBackupService();
        ReflectionTestUtils.setField(service, "backupDirectory", nonExistent.toString());
        ReflectionTestUtils.setField(service, "pgDumpPath", "non_existent_pg_dump_cmd");
        ReflectionTestUtils.setField(service, "datasourceUrl", "jdbc:postgresql://localhost:5432/testdb");
        ReflectionTestUtils.setField(service, "datasourceUsername", "postgres");
        ReflectionTestUtils.setField(service, "datasourcePassword", "postgres");

        // The process execution will fail because pg_dump executable is fake,
        // but the directory must have been created successfully prior to process invocation!
        DatabaseBackupService.BackupResult result = service.createBackup("TEST_RUN");

        assertTrue(Files.exists(nonExistent), "Backup directory must be automatically created");
        assertFalse(result.success());
    }

    @Test
    @DisplayName("GIVEN a prod database WHEN naming the dump THEN the file name carries the database name, not the profile")
    void testBackupFileNameUsesDatabaseName() {
        assertEquals("mithron_prod_2026-11-22.dump",
                DatabaseBackupService.backupFileName("mithron_prod", "2026-11-22"));
    }

    @Test
    @DisplayName("R05: a dump is slow when over the absolute limit or over three times the previous dump")
    void testSlowDumpRule() {
        assertTrue(DatabaseBackupService.isSlowDump(1300, 1200, 0));
        assertFalse(DatabaseBackupService.isSlowDump(900, 1200, 0));
        assertTrue(DatabaseBackupService.isSlowDump(700, 1200, 200));     // 3.5x the previous run
        assertFalse(DatabaseBackupService.isSlowDump(500, 1200, 200));
        assertFalse(DatabaseBackupService.isSlowDump(50, 1200, 10));      // tiny previous runs are not a baseline
    }

    @Test
    @DisplayName("R05: only plain table names are accepted for the data exclusion list")
    void testExcludedTablesAreSanitised() {
        DatabaseBackupService service = new DatabaseBackupService();
        ReflectionTestUtils.setField(service, "excludeTableData",
                "volume_time_window_baseline, volume_daily_baseline ,bad;drop table x,,a-b");

        assertEquals(java.util.List.of("volume_time_window_baseline", "volume_daily_baseline"), service.excludedTables());
    }

    @Test
    @DisplayName("R05: the default exclusion list is the two regenerable volume baseline tables")
    void testDefaultExcludedTables() {
        DatabaseBackupService service = new DatabaseBackupService();
        assertEquals(java.util.List.of("volume_time_window_baseline", "volume_daily_baseline"), service.excludedTables());
    }

    @Test
    @DisplayName("R05: the free-space check reports the free gigabytes of the backup drive")
    void testFreeSpaceCheck(@TempDir Path tempDir) {
        DatabaseBackupService service = new DatabaseBackupService();
        ReflectionTestUtils.setField(service, "minFreeGb", Long.MAX_VALUE);   // forces the alert path

        long freeGb = service.checkFreeSpace(tempDir);

        assertTrue(freeGb >= 0L);
    }

    @Test
    @DisplayName("R05: a failed dump leaves no partial file behind")
    void testFailedDumpLeavesNoPartialFile(@TempDir Path tempDir) throws IOException {
        DatabaseBackupService service = new DatabaseBackupService();
        ReflectionTestUtils.setField(service, "backupDirectory", tempDir.toString());
        ReflectionTestUtils.setField(service, "pgDumpPath", "non_existent_pg_dump_cmd");
        ReflectionTestUtils.setField(service, "datasourceUrl", "jdbc:postgresql://localhost:5432/testdb");
        ReflectionTestUtils.setField(service, "datasourceUsername", "postgres");
        ReflectionTestUtils.setField(service, "datasourcePassword", "postgres");

        assertFalse(service.createBackup("TEST_RUN").success());

        File[] dumps = tempDir.toFile().listFiles((dir, name) -> name.endsWith(".dump"));
        assertEquals(0, dumps == null ? 0 : dumps.length);
    }
}
