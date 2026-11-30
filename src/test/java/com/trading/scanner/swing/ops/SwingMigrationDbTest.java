package com.trading.scanner.swing.ops;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Needs a scratch Postgres database (never prod): run with -Dswing.test.url=jdbc:postgresql://localhost:5432/swing_scratch
 * -Dswing.test.user=... -Dswing.test.password=... and -Dgroups=replay. Proves the migrations apply from empty, are repeatable,
 * and that every swing table and column has a description (the data dictionary is complete).
 */
@Tag("replay")
class SwingMigrationDbTest {

    @Test
    void migrationsApplyTwiceAndEveryTableAndColumnIsDescribed() {
        var ds = new DriverManagerDataSource(System.getProperty("swing.test.url"), System.getProperty("swing.test.user"), System.getProperty("swing.test.password"));
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("DROP SCHEMA IF EXISTS swing CASCADE");
        var migration = new SwingMigration(ds);
        migration.run(new DefaultApplicationArguments());
        migration.run(new DefaultApplicationArguments());

        assertEquals(5, jdbc.queryForObject("SELECT count(*) FROM swing.schema_history WHERE success AND type = 'SQL'", Integer.class));
        assertTrue(jdbc.queryForObject("SELECT count(DISTINCT table_name) FROM swing.ops_data_dictionary", Integer.class) >= 25);
        assertEquals(0, jdbc.queryForObject(
                "SELECT count(*) FROM swing.ops_data_dictionary WHERE coalesce(table_description,'') = '' OR coalesce(column_description,'') = ''", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE n.nspname = 'swing' AND p.proname = 'describe'", Integer.class));
    }
}
