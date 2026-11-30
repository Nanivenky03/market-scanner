package com.trading.scanner.swing.ops;

import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SwingMigrationAndPropertiesTest {

    @Test
    void aFailingMigrationIsLoggedAndNeverStopsTheApplication() {
        var unreachable = new DriverManagerDataSource("jdbc:postgresql://localhost:1/nothing", "nobody", "nothing");
        assertDoesNotThrow(() -> new SwingMigration(unreachable).run(new DefaultApplicationArguments()));
    }

    @Test
    void swingIsOffByDefaultAndEverySettingHasASafeDefault() {
        SwingProperties p = new Binder(new MapConfigurationPropertySource(Map.of())).bindOrCreate("swing", SwingProperties.class);
        assertFalse(p.enabled());
        assertEquals(List.of("EQ", "BE", "BZ", "SM", "ST"), p.series());
        assertEquals("18:30", p.firstAttemptTime());
        assertEquals("00:30", p.lastAttemptTime());
        assertEquals("07:30", p.catchUpStartTime());
        assertEquals("08:45", p.catchUpEndTime());
        assertEquals(3, p.httpAttempts());
        assertEquals(0.10, p.rowCountTolerance(), 1e-12);
        assertEquals(3, p.rawFileRetentionYears());
        assertEquals(30, p.corporateActionLookaheadDays());
        assertTrue(p.bhavcopyUrl().contains("BhavCopy_NSE_CM_0_0_0_%1$tY%1$tm%1$td_F_0000.csv.zip"));
        assertTrue(p.corporateActionUrl().contains("corporates-corporateActions"));
        assertEquals(String.format(p.bhavcopyUrl(), java.time.LocalDate.of(2026, 11, 26)), "https://nsearchives.nseindia.com/content/cm/BhavCopy_NSE_CM_0_0_0_20261126_F_0000.csv.zip");
        assertEquals(String.format(p.indexUrl(), java.time.LocalDate.of(2026, 11, 26)), "https://nsearchives.nseindia.com/content/indices/ind_close_all_26112026.csv");
        assertEquals(String.format(p.deliveryUrl(), java.time.LocalDate.of(2026, 11, 26)), "https://nsearchives.nseindia.com/archives/equities/mto/MTO_26112026.DAT");
    }

    @Test
    void settingsCanBeOverridden() {
        SwingProperties p = new Binder(new MapConfigurationPropertySource(Map.of("swing.enabled", "true", "swing.series", "EQ,BE", "swing.http-attempts", "5", "swing.first-attempt-time", "19:00"))).bindOrCreate("swing", SwingProperties.class);
        assertTrue(p.enabled());
        assertEquals(List.of("EQ", "BE"), p.series());
        assertEquals(5, p.httpAttempts());
        assertEquals("19:00", p.firstAttemptTime());
    }
}
