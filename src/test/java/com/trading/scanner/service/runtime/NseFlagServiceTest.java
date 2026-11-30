package com.trading.scanner.service.runtime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** R09: the three NSE flag sources are independent, parsed as NSE publishes them, with a last-good fallback. */
class NseFlagServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private static final String BAN = "Securities in Ban For Trade Date 25-NOV-2026:\n1,MANAPPURAM\n2,SAIL\n";

    private static final String ACTIONS = "[{\"exDate\":\"25-Nov-2026\",\"subject\":\"Face Value Split (Sub-Division) - From Rs 10/- Per Share To Re 1/- Per Share\",\"symbol\":\"SPLITCO\"},"
            + "{\"exDate\":\"25-Nov-2026\",\"subject\":\"Bonus 1:1\",\"symbol\":\"BONUSCO\"},"
            + "{\"exDate\":\"25-Nov-2026\",\"subject\":\"Interim Dividend - Rs 2 Per Share\",\"symbol\":\"DIVCO\"},"
            + "{\"exDate\":\"26-Nov-2026\",\"subject\":\"Bonus 2:1\",\"symbol\":\"TOMORROWCO\"}]";

    private static final String MEETINGS = "["
            + "{\"bm_symbol\":\"RESULTSCO\",\"bm_date\":\"24-Nov-2026\",\"bm_purpose\":\"Financial Results\",\"bm_desc\":\"consider the Unaudited Financial results\"},"
            + "{\"bm_symbol\":\"OLDCO\",\"bm_date\":\"18-Nov-2026\",\"bm_purpose\":\"Financial Results\",\"bm_desc\":\"x\"},"
            + "{\"bm_symbol\":\"FUTURECO\",\"bm_date\":\"27-Nov-2026\",\"bm_purpose\":\"Financial Results\",\"bm_desc\":\"x\"},"
            + "{\"bm_symbol\":\"DIVIDENDCO\",\"bm_date\":\"25-Nov-2026\",\"bm_purpose\":\"Dividend\",\"bm_desc\":\"consider interim dividend\"}]";

    private NseFlagService service;
    private Path dir;

    @BeforeEach
    void setUp(@TempDir Path tempDir) {
        dir = tempDir;
        service = new NseFlagService();
        ReflectionTestUtils.setField(service, "directory", dir.toString());
    }

    private void fetcher(String ban, String actions, String meetings) {
        service.setFetcher(url -> {
            String body = url.contains("fo_secban") ? ban
                    : url.contains("corporates-corporateActions") ? actions
                    : meetings;
            if (body == null) {
                throw new IllegalStateException("simulated fetch failure for " + url);
            }
            return body;
        });
    }

    @Test
    @DisplayName("GIVEN NSE's published formats WHEN refreshed THEN the ban list, price-changing ex-dates and recent results meetings are flagged")
    void parsesTheThreeSources() {
        fetcher(BAN, ACTIONS, MEETINGS);

        NseFlagService.Status status = service.refresh(TODAY);

        assertThat(status.banAvailable() && status.corporateActionsAvailable() && status.boardMeetingsAvailable()).isTrue();
        assertThat(service.isInFoBan("manappuram", TODAY)).isTrue();
        assertThat(service.isInFoBan("RELIANCE", TODAY)).isFalse();
        assertThat(service.hasCorporateAction("SPLITCO", TODAY)).isTrue();
        assertThat(service.hasCorporateAction("BONUSCO", TODAY)).isTrue();
        assertThat(service.hasCorporateAction("DIVCO", TODAY)).isFalse();          // plain dividend does not skip
        assertThat(service.hasCorporateAction("TOMORROWCO", TODAY)).isFalse();     // other ex-date
        assertThat(service.hadResultsRecently("RESULTSCO", TODAY)).isTrue();
        assertThat(service.hadResultsRecently("OLDCO", TODAY)).isFalse();          // more than 3 days ago
        assertThat(service.hadResultsRecently("FUTURECO", TODAY)).isFalse();       // not yet held
        assertThat(service.hadResultsRecently("DIVIDENDCO", TODAY)).isFalse();     // not a results meeting
    }

    @Test
    @DisplayName("GIVEN flags for today WHEN asked about another date THEN nothing is flagged")
    void flagsApplyOnlyToTheirDate() {
        fetcher(BAN, ACTIONS, MEETINGS);
        service.refresh(TODAY);

        assertThat(service.isInFoBan("SAIL", TODAY.plusDays(1))).isFalse();
        assertThat(service.hasCorporateAction("SPLITCO", TODAY.minusDays(1))).isFalse();
    }

    @Test
    @DisplayName("GIVEN one source fails WHEN refreshed THEN the other two still load (independent)")
    void sourcesAreIndependent() {
        fetcher(null, ACTIONS, MEETINGS);

        NseFlagService.Status status = service.refresh(TODAY);

        assertThat(status.banAvailable()).isFalse();
        assertThat(status.corporateActionsAvailable()).isTrue();
        assertThat(status.boardMeetingsAvailable()).isTrue();
        assertThat(service.hasCorporateAction("SPLITCO", TODAY)).isTrue();
        assertThat(service.isInFoBan("SAIL", TODAY)).isFalse();
    }

    @Test
    @DisplayName("GIVEN the ban list is for a different date WHEN refreshed THEN it is rejected as stale")
    void staleBanListIsRejected() {
        fetcher("Securities in Ban For Trade Date 20-NOV-2026:\n1,SAIL\n", ACTIONS, MEETINGS);

        assertThat(service.refresh(TODAY).banAvailable()).isFalse();
        assertThat(service.isInFoBan("SAIL", TODAY)).isFalse();
    }

    @Test
    @DisplayName("GIVEN a successful fetch earlier today and a failing one later WHEN refreshed THEN the saved copy is used")
    void usesTheSavedCopyWhenAFetchFails() {
        fetcher(BAN, ACTIONS, MEETINGS);
        service.refresh(TODAY);

        NseFlagService again = new NseFlagService();
        ReflectionTestUtils.setField(again, "directory", dir.toString());
        again.setFetcher(url -> { throw new IllegalStateException("NSE down"); });
        NseFlagService.Status status = again.refresh(TODAY);

        assertThat(status.banAvailable() && status.corporateActionsAvailable() && status.boardMeetingsAvailable()).isTrue();
        assertThat(again.isInFoBan("MANAPPURAM", TODAY)).isTrue();
        assertThat(again.hasCorporateAction("BONUSCO", TODAY)).isTrue();
        assertThat(again.hadResultsRecently("RESULTSCO", TODAY)).isTrue();
    }

    @Test
    @DisplayName("GIVEN yesterday's ban list copy and a failing fetch WHEN refreshed THEN the ban list is NOT reused (it is only valid for its date)")
    void banListCopyOfAnotherDayIsNotReused() throws Exception {
        Files.writeString(dir.resolve("fo-ban-" + TODAY.minusDays(1) + ".txt"), BAN);
        service.setFetcher(url -> { throw new IllegalStateException("NSE down"); });

        assertThat(service.refresh(TODAY).banAvailable()).isFalse();
    }

    @Test
    @DisplayName("GIVEN a corporate-actions copy from three days ago and a failing fetch WHEN refreshed THEN it is reused for today's ex-dates")
    void olderCorporateActionCopyStillCoversToday() throws Exception {
        Files.writeString(dir.resolve("corporate-actions-" + TODAY.minusDays(3) + ".txt"), ACTIONS);
        service.setFetcher(url -> { throw new IllegalStateException("NSE down"); });

        NseFlagService.Status status = service.refresh(TODAY);

        assertThat(status.corporateActionsAvailable()).isTrue();
        assertThat(service.hasCorporateAction("SPLITCO", TODAY)).isTrue();
    }

    @Test
    @DisplayName("GIVEN garbage responses WHEN refreshed THEN every source is reported unavailable and nothing is flagged")
    void garbageIsNotTrusted() {
        fetcher("<html>Access Denied</html>", "<html>Access Denied</html>", "not json");

        NseFlagService.Status status = service.refresh(TODAY);

        assertThat(status.banAvailable()).isFalse();
        assertThat(status.corporateActionsAvailable()).isFalse();
        assertThat(status.boardMeetingsAvailable()).isFalse();
        assertThat(service.isInFoBan("SAIL", TODAY)).isFalse();
    }

    @Test
    @DisplayName("parseBanSymbols / parseBanDate handle the real file layout")
    void banFileParsing() {
        assertThat(NseFlagService.parseBanSymbols(BAN)).isEqualTo(Set.of("MANAPPURAM", "SAIL"));
        assertThat(NseFlagService.parseBanDate(BAN)).isEqualTo(TODAY);
        assertThat(NseFlagService.parseBanSymbols("")).isEmpty();
        assertThat(NseFlagService.parseBanDate("no date here")).isNull();
        assertThat(List.of(NseFlagService.parseBanSymbols(null))).hasSize(1);
    }
}
