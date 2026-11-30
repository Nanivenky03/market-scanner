package com.trading.scanner.swing.ops;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

/** All swing settings (prefix swing.*). Every URL and time is configurable because NSE changes file locations and formats from time to time. */
@ConfigurationProperties(prefix = "swing")
public record SwingProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("data/swing-raw") String archiveDir,
        @DefaultValue("data/swing-raw/manual-drop") String manualDropDir,
        @DefaultValue("https://nsearchives.nseindia.com/content/cm/BhavCopy_NSE_CM_0_0_0_%1$tY%1$tm%1$td_F_0000.csv.zip") String bhavcopyUrl,
        @DefaultValue("https://nsearchives.nseindia.com/content/indices/ind_close_all_%1$td%1$tm%1$tY.csv") String indexUrl,
        @DefaultValue("https://nsearchives.nseindia.com/archives/equities/mto/MTO_%1$td%1$tm%1$tY.DAT") String deliveryUrl,
        @DefaultValue("https://www.nseindia.in/") String nseHomeUrl,
        @DefaultValue("https://www.nseindia.in/api/corporates-corporateActions?index=equities&from_date=%s&to_date=%s") String corporateActionUrl,
        @DefaultValue("3") int httpAttempts,
        @DefaultValue("20") int httpBackoffSeconds,
        @DefaultValue({"EQ", "BE", "BZ", "SM", "ST"}) List<String> series,
        @DefaultValue("0.10") double rowCountTolerance,
        @DefaultValue("30") int corporateActionLookaheadDays,
        @DefaultValue("18:30") String firstAttemptTime,
        @DefaultValue("00:30") String lastAttemptTime,
        @DefaultValue("07:30") String catchUpStartTime,
        @DefaultValue("08:45") String catchUpEndTime,
        @DefaultValue("10") int pollMinutes,
        @DefaultValue("3") int rawFileRetentionYears) {
}
