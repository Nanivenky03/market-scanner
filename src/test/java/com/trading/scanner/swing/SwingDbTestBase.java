package com.trading.scanner.swing;

import com.trading.scanner.swing.ops.SwingMigration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;

/**
 * Base of every swing test that needs the database. Needs a scratch Postgres database (never prod):
 * -Dswing.test.url / user / password and -Dtest.excluded.groups=none. Every test starts on a freshly migrated, empty swing schema.
 */
@Tag("replay")
public abstract class SwingDbTestBase {

    protected DriverManagerDataSource ds;
    protected JdbcTemplate jdbc;
    protected TransactionTemplate tx;

    @BeforeEach
    protected void freshSchema() {
        ds = new DriverManagerDataSource(System.getProperty("swing.test.url"), System.getProperty("swing.test.user"), System.getProperty("swing.test.password"));
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        jdbc.execute("DROP SCHEMA IF EXISTS swing CASCADE");
        new SwingMigration(ds).run(new DefaultApplicationArguments());
    }

    protected long sec(String symbol, String type) {
        return jdbc.queryForObject("INSERT INTO swing.symbol_config (current_symbol, current_isin, security_type, current_series, last_traded_on) VALUES (?,?,?,'EQ','2026-11-27') RETURNING security_id", Long.class, symbol, "INE_" + symbol, type);
    }

    protected long secId(String symbol) {
        return jdbc.queryForList("SELECT security_id FROM swing.symbol_config WHERE current_symbol = ?", Long.class, symbol).stream().findFirst().orElseGet(() -> sec(symbol, symbol.contains("BEES") ? "ETF" : "EQUITY"));
    }

    /** Raw and adjusted price rows of one day for a security (the same numbers in both, factor 1). */
    protected void price(String symbol, LocalDate day, double open, double high, double low, double close, long volume, double tradedValue) {
        long id = secId(symbol);
        if (jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config_history WHERE security_id = ?", Integer.class, id) == 0) {
            jdbc.update("INSERT INTO swing.symbol_config_history (security_id, symbol, isin, valid_from) VALUES (?,?,?,'2000-01-01')", id, symbol, "INE_" + symbol);
        }
        jdbc.update("INSERT INTO swing.raw_nse_stock_prices (trade_date, symbol, series, isin, open_price, high_price, low_price, close_price, volume, traded_value) VALUES (?,?,'EQ',?,?,?,?,?,?,?)", day, symbol, "INE_" + symbol, open, high, low, close, volume, tradedValue);
        jdbc.update("INSERT INTO swing.daily_stock_prices (security_id, trade_date, open_price, high_price, low_price, close_price, volume, traded_value, cumulative_factor) VALUES (?,?,?,?,?,?,?,?,1)", id, day, open, high, low, close, volume, tradedValue);
    }

    protected void price(String symbol, LocalDate day, double close) {
        price(symbol, day, close, close * 1.01, close * 0.99, close, 1000, close * 1000);
    }
}
