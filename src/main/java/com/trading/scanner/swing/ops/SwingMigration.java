package com.trading.scanner.swing.ops;

import lombok.extern.slf4j.Slf4j;
import org.flywaydb.core.Flyway;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;

/**
 * Runs the swing schema migrations (S001, S002, ...) in their own history table swing.schema_history.
 * This is a runner and not a Flyway bean on purpose: a second Flyway bean would switch off Spring Boot's migration
 * of the intraday schema (V migrations). Does nothing unless swing.enabled=true.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class SwingMigration implements ApplicationRunner {

    private final DataSource dataSource;

    public SwingMigration(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            var result = Flyway.configure().dataSource(dataSource).locations("classpath:db/swing").schemas("swing")
                    .defaultSchema("swing").table("schema_history").sqlMigrationPrefix("S").createSchemas(true).load().migrate();
            log.info("Swing schema migrated to {} ({} migrations applied)", result.targetSchemaVersion, result.migrationsExecuted);
        } catch (RuntimeException e) {
            // swing must never take the intraday application down: the nightly swing jobs will fail and alert until this is fixed
            log.error("SWING SCHEMA MIGRATION FAILED, swing jobs will not work: {}", e.getMessage(), e);
        }
    }
}
