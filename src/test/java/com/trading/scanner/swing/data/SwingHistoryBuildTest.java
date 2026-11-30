package com.trading.scanner.swing.data;

import com.trading.scanner.swing.ops.SwingMigration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDate;

/**
 * Runner for the history load on a scratch (later: production) database, never part of a normal build:
 * -Dswing.test.url/user/password, -Dtest.excluded.groups=none and -Dswing.phase=migrate (creates the swing schema) or
 * -Dswing.phase=rights (classify and settle the loaded rights announcements, rebuild the securities they changed) or
 * -Dswing.phase=build (step 3: builds prices, universe, indicators and regime with the production MarketDataBuilder after
 * reference/swing_history_load.sh has loaded the raw data).
 */
@Tag("replay")
class SwingHistoryBuildTest {

    @Test
    void run() {
        var ds = new DriverManagerDataSource(System.getProperty("swing.test.url"), System.getProperty("swing.test.user"), System.getProperty("swing.test.password"));
        String phase = System.getProperty("swing.phase", "none");
        if (phase.equals("migrate")) { new SwingMigration(ds).run(new DefaultApplicationArguments()); return; }
        if (phase.equals("rights")) {
            var jdbc = new JdbcTemplate(ds);
            var actions = new CorporateActionService(jdbc);
            var b = new MarketDataBuilder(jdbc);
            System.out.println("RIGHTS classified " + actions.classifyNew());
            var applied = actions.settle(LocalDate.now());
            System.out.println("RIGHTS applied " + applied.size());
            for (var a : applied) b.recordAdjustment(a, "HISTORY_RIGHTS");
            System.out.println("RIGHTS rebuilt " + applied.size() + " securities");
            return;
        }
        if (!phase.equals("build")) return;
        var jdbc = new JdbcTemplate(ds);
        jdbc.setQueryTimeout(0);
        var b = new MarketDataBuilder(jdbc);
        LocalDate from = LocalDate.parse(System.getProperty("swing.from", "2016-01-01")), to = LocalDate.now();
        long t0 = System.currentTimeMillis();
        System.out.println("BUILD prices " + b.buildPrices(from, to) + " rows, " + (System.currentTimeMillis() - t0) / 1000 + "s");
        System.out.println("BUILD universe " + b.buildUniverse(from) + " rows, " + (System.currentTimeMillis() - t0) / 1000 + "s");
        System.out.println("BUILD indicators " + b.buildIndicators(from, to) + " rows, " + (System.currentTimeMillis() - t0) / 1000 + "s");
        System.out.println("BUILD regime " + b.buildRegime(from, to) + " rows, " + (System.currentTimeMillis() - t0) / 1000 + "s");
        jdbc.execute("ANALYZE");
    }
}
