package com.trading.scanner.service.backup;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Production automated database backup engine using PostgreSQL's native pg_dump.
 * Exports compressed custom format dumps (-Fc), enforces a rolling 10-file retention
 * policy, and supports zero-touch directory auto-creation across Windows and Linux.
 */
@Service
@Slf4j
public class DatabaseBackupService {

    private static final Pattern JDBC_URL_PATTERN = Pattern.compile(
            "jdbc:postgresql://([^:/]+)(?::(\\d+))?/([^?]+)"
    );

    private static final List<String> KNOWN_WINDOWS_PG_PATHS = List.of(
            "C:\\Program Files\\PostgreSQL\\17\\bin\\pg_dump.exe",
            "C:\\Program Files\\PostgreSQL\\16\\bin\\pg_dump.exe",
            "C:\\Program Files\\PostgreSQL\\15\\bin\\pg_dump.exe",
            "C:\\Program Files\\PostgreSQL\\14\\bin\\pg_dump.exe"
    );

    @Value("${backup.directory:backups}")
    private String backupDirectory;

    @Value("${backup.pgdump.path:pg_dump}")
    private String pgDumpPath;

    @Value("${backup.retention.files:10}")
    private int retentionFiles;

    /** pg_dump gets this long before it is killed; the nightly dump grows with the database (about 0.8 GB today). */
    @Value("${backup.timeout-minutes:60}")
    private long timeoutMinutes = 60L;

    /** A dump slower than this raises an error in the log (an early warning that the timeout is getting close). */
    @Value("${backup.slow-dump-seconds:1200}")
    private long slowDumpSeconds = 1200L;

    /** Free space below this on the backup drive raises an error in the log. */
    @Value("${backup.min-free-gb:50}")
    private long minFreeGb = 50L;

    /**
     * Tables whose rows are rebuilt by the application (volume baselines: the pre-market pipeline recomputes them
     * from stored candles and daily bars), so only their structure goes into the dump.
     */
    @Value("${backup.exclude-table-data:volume_time_window_baseline,volume_daily_baseline}")
    private String excludeTableData = "volume_time_window_baseline,volume_daily_baseline";

    @Value("${spring.datasource.url:jdbc:postgresql://localhost:5432/mithron_dev}")
    private String datasourceUrl;

    @Value("${spring.datasource.username:postgres}")
    private String datasourceUsername;

    @Value("${spring.datasource.password:postgres}")
    private String datasourcePassword;

    public record BackupResult(
            boolean success,
            String filePath,
            long sizeBytes,
            int totalBackupsRetained,
            int deletedOldBackups,
            String message
    ) {}

    /**
     * Executes a PostgreSQL database dump using pg_dump with custom compression (-Fc). The swing schema is left out: it has its own
     * dump (createSwingBackup), so the two systems can be restored independently.
     */
    public synchronized BackupResult createBackup(String triggerReason) {
        return runDump(triggerReason, false);
    }

    /** Dumps only the swing schema, to its own file (database_swing_date.dump), with its own retention. */
    public synchronized BackupResult createSwingBackup(String triggerReason) {
        return runDump(triggerReason, true);
    }

    private BackupResult runDump(String triggerReason, boolean swing) {
        log.info("[BACKUP] Starting automated {} backup. triggerReason='{}', directory='{}'",
                swing ? "swing schema" : "database", triggerReason, backupDirectory);

        try {
            Path targetDir = Paths.get(backupDirectory).toAbsolutePath().normalize();
            if (!Files.exists(targetDir)) {
                Files.createDirectories(targetDir);
                log.info("[BACKUP] Created database backup directory: {}", targetDir);
            }

            String executable = resolvePgDumpExecutable();
            DatabaseConnectionDetails db = parseConnectionDetails(datasourceUrl);

            String dateStr = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);
            String fileName = swing ? swingBackupFileName(db.databaseName(), dateStr) : backupFileName(db.databaseName(), dateStr);
            Path targetFile = targetDir.resolve(fileName);

            checkFreeSpace(targetDir);
            long startedAt = System.currentTimeMillis();

            List<String> command = new ArrayList<>(List.of(
                    executable,
                    "-h", db.host(),
                    "-p", String.valueOf(db.port()),
                    "-U", datasourceUsername,
                    "-d", db.databaseName(),
                    "-Fc"
            ));
            command.add(swing ? "--schema=swing" : "--exclude-schema=swing");
            if (!swing) {
                for (String table : excludedTables()) {
                    command.add("--exclude-table-data=" + table);
                }
            }
            command.add("-f");
            command.add(targetFile.toString());

            log.info("[BACKUP] Executing command: {} -h {} -p {} -U {} -d {} -Fc -f {}",
                    executable, db.host(), db.port(), datasourceUsername, db.databaseName(), targetFile);

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.environment().put("PGPASSWORD", datasourcePassword != null ? datasourcePassword : "");
            pb.redirectErrorStream(true);

            Process process = pb.start();
            StringBuilder processOutput = new StringBuilder();

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    processOutput.append(line).append(System.lineSeparator());
                }
            }

            boolean finished = process.waitFor(timeoutMinutes, TimeUnit.MINUTES);
            if (!finished) {
                process.destroyForcibly();
                deletePartialDump(targetFile);
                log.error("[BACKUP] pg_dump timed out after {} minutes; the partial file was removed", timeoutMinutes);
                return new BackupResult(false, null, 0, 0, 0, "pg_dump timed out after " + timeoutMinutes + " minutes");
            }

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                deletePartialDump(targetFile);
                log.error("[BACKUP] pg_dump failed with exitCode={}. Output: {}", exitCode, processOutput);
                return new BackupResult(false, null, 0, 0, 0,
                        "pg_dump exited with error code " + exitCode + ": " + processOutput);
            }

            long sizeBytes = Files.exists(targetFile) ? Files.size(targetFile) : 0L;
            long durationSeconds = (System.currentTimeMillis() - startedAt) / 1000L;
            log.info("[BACKUP] Database backup completed successfully: file={}, size={} MB, took {} s",
                    targetFile.getFileName(), String.format("%.2f", sizeBytes / (1024.0 * 1024.0)), durationSeconds);
            if (isSlowDump(durationSeconds, slowDumpSeconds, lastDumpSeconds)) {
                log.error("[BACKUP] ALERT the dump took {} s (alert at {} s, previous dump {} s, timeout {} min): "
                        + "check database growth and disk speed", durationSeconds, slowDumpSeconds, lastDumpSeconds,
                        timeoutMinutes);
            }
            lastDumpSeconds = durationSeconds;
            checkFreeSpace(targetDir);

            int deletedCount = purgeOldBackups(targetDir);

            int remainingCount = countExistingBackups(targetDir);

            return new BackupResult(
                    true,
                    targetFile.toString(),
                    sizeBytes,
                    remainingCount,
                    deletedCount,
                    "Backup created successfully (" + String.format("%.2f", sizeBytes / (1024.0 * 1024.0)) + " MB)"
            );

        } catch (Exception ex) {
            log.error("[BACKUP] Exception occurred while executing database backup: {}", ex.getMessage(), ex);
            return new BackupResult(false, null, 0, 0, 0, "Backup error: " + ex.getMessage());
        }
    }

    private volatile long lastDumpSeconds = 0L;

    /** True when a dump took longer than the absolute limit, or more than three times the previous dump. */
    static boolean isSlowDump(long seconds, long slowLimitSeconds, long previousSeconds) {
        return seconds > slowLimitSeconds || (previousSeconds > 60L && seconds > 3L * previousSeconds);
    }

    List<String> excludedTables() {
        List<String> tables = new ArrayList<>();
        if (excludeTableData != null) {
            for (String table : excludeTableData.split(",")) {
                String name = table.trim();
                if (name.matches("[A-Za-z0-9_]+")) {
                    tables.add(name);
                }
            }
        }
        return tables;
    }

    /** A failed or timed-out dump leaves a partial file that must not count as a backup. */
    private void deletePartialDump(Path targetFile) {
        try {
            Files.deleteIfExists(targetFile);
        } catch (IOException ex) {
            log.error("[BACKUP] could not delete the partial dump {}: {}", targetFile, ex.getMessage());
        }
    }

    /** Raises an error in the log when the backup drive is nearly full. Returns the free gigabytes (or -1). */
    public long checkFreeSpace(Path directory) {
        try {
            Path dir = directory != null ? directory : Paths.get(backupDirectory).toAbsolutePath().normalize();
            Files.createDirectories(dir);
            long freeGb = Files.getFileStore(dir).getUsableSpace() / (1024L * 1024L * 1024L);
            if (freeGb < minFreeGb) {
                log.error("[DISK] ALERT only {} GB free on the backup drive ({}); the limit is {} GB",
                        freeGb, dir.getRoot(), minFreeGb);
            }
            return freeGb;
        } catch (Exception ex) {
            log.error("[DISK] could not check free space: {}", ex.getMessage());
            return -1L;
        }
    }

    /** Daily disk check, independent of the nightly dump. */
    @org.springframework.scheduling.annotation.Scheduled(
            cron = "${backup.space-check-cron:0 30 7 * * *}", zone = "${runtime.schedule.zone:Asia/Kolkata}")
    public void scheduledFreeSpaceCheck() {
        checkFreeSpace(null);
    }

    /**
     * Names the file after the database actually dumped (e.g. mithron_prod), never after the Spring
     * profile, so a prod dump can never be mistaken for a dev dump.
     */
    static String backupFileName(String databaseName, String dateIso) {
        return databaseName + "_" + dateIso + ".dump";
    }

    static String swingBackupFileName(String databaseName, String dateIso) {
        return databaseName + "_swing_" + dateIso + ".dump";
    }

    static boolean isSwingDump(String fileName) {
        return fileName.contains("_swing_");
    }

    /**
     * Purges backup files beyond the retention limit, keeping the newest N files.
     */
    public int purgeOldBackups(Path targetDir) {
        try {
            File[] files = targetDir.toFile().listFiles((dir, name) -> name.endsWith(".dump"));
            if (files == null) {
                return 0;
            }
            int deleted = 0;
            for (boolean swing : new boolean[]{false, true}) {      // the two kinds of dump are kept separately: the newest N of each
                List<File> fileList = new ArrayList<>();
                for (File f : files) {
                    if (isSwingDump(f.getName()) == swing) {
                        fileList.add(f);
                    }
                }
                fileList.sort(Comparator.comparingLong(File::lastModified).reversed());
                for (int i = retentionFiles; i < fileList.size(); i++) {
                    File toDelete = fileList.get(i);
                    if (toDelete.delete()) {
                        log.info("[BACKUP] Purged expired backup file: {}", toDelete.getName());
                        deleted++;
                    } else {
                        log.warn("[BACKUP] Failed to delete expired backup file: {}", toDelete.getName());
                    }
                }
            }
            return deleted;
        } catch (Exception ex) {
            log.warn("[BACKUP] Error during backup retention purge: {}", ex.getMessage());
            return 0;
        }
    }

    private int countExistingBackups(Path targetDir) {
        File[] files = targetDir.toFile().listFiles((dir, name) -> name.endsWith(".dump"));
        return files != null ? files.length : 0;
    }

    private String resolvePgDumpExecutable() {
        if (pgDumpPath != null && !pgDumpPath.isBlank() && !"pg_dump".equalsIgnoreCase(pgDumpPath.trim())) {
            File custom = new File(pgDumpPath);
            if (custom.exists() && custom.canExecute()) {
                return custom.getAbsolutePath();
            }
        }

        // On Windows, try standard installation directories if simple "pg_dump" is configured
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        if (isWindows) {
            for (String knownPath : KNOWN_WINDOWS_PG_PATHS) {
                File file = new File(knownPath);
                if (file.exists()) {
                    log.info("[BACKUP] Detected Windows PostgreSQL pg_dump binary at: {}", knownPath);
                    return file.getAbsolutePath();
                }
            }
        }

        return pgDumpPath != null && !pgDumpPath.isBlank() ? pgDumpPath.trim() : "pg_dump";
    }

    private record DatabaseConnectionDetails(String host, int port, String databaseName) {}

    private DatabaseConnectionDetails parseConnectionDetails(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return new DatabaseConnectionDetails("localhost", 5432, "mithron_dev");
        }
        Matcher matcher = JDBC_URL_PATTERN.matcher(jdbcUrl);
        if (matcher.find()) {
            String host = matcher.group(1);
            String portStr = matcher.group(2);
            String db = matcher.group(3);
            int port = (portStr != null && !portStr.isBlank()) ? Integer.parseInt(portStr) : 5432;
            return new DatabaseConnectionDetails(host, port, db);
        }
        return new DatabaseConnectionDetails("localhost", 5432, "mithron_dev");
    }
}
