package com.trading.scanner.service.data;

import com.trading.scanner.service.data.TickSanityGuard.Verdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class TickSanityGuardTest {

    private static final String KEY = "NSE|ONGC";
    private static final LocalDate DAY = LocalDate.of(2026, 11, 23);

    private final TickSanityGuard guard = new TickSanityGuard();

    @Test
    @DisplayName("GIVEN the corrupt values seen in prod (5.6e12, 0.01, negative, NaN) WHEN checked THEN each is rejected as a bad price")
    void rejectsTheKnownCorruptPrices() {
        for (double bad : new double[] { 5.629499534213e12, 2.81474976710656e16, 0.01, -3.0, 0.0, Double.NaN,
                Double.POSITIVE_INFINITY, 500_000.01 }) {
            assertThat(guard.check(KEY, DAY, bad, 100L, () -> 250.0)).as("price %s", bad).isEqualTo(Verdict.BAD_PRICE);
        }
        assertThat(guard.check(KEY, DAY, null, 100L, () -> 250.0)).isEqualTo(Verdict.BAD_PRICE);
    }

    @Test
    @DisplayName("GIVEN a normal price WHEN checked THEN accepted, and the baseline moves with accepted ticks")
    void acceptsNormalTicksAndFollowsTheBaseline() {
        assertThat(guard.check(KEY, DAY, 250.0, 100L, () -> 249.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check(KEY, DAY, 260.0, 120L, () -> 249.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check(KEY, DAY, 290.0, 130L, () -> 249.0)).isEqualTo(Verdict.OK);   // 11.5% above last
        assertThat(guard.check(KEY, DAY, 330.0, 140L, () -> 249.0)).isEqualTo(Verdict.OK);   // 13.8% above last
        assertThat(guard.rejectedToday(KEY, DAY)).isZero();
    }

    @Test
    @DisplayName("GIVEN an accepted price WHEN a tick is more than 25% away THEN PRICE_JUMP; both directions; a genuine tick after it is still accepted")
    void rejectsJumpsInBothDirections() {
        assertThat(guard.check(KEY, DAY, 100.0, 10L, () -> 100.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check(KEY, DAY, 126.0, 11L, () -> 100.0)).isEqualTo(Verdict.PRICE_JUMP);
        assertThat(guard.check(KEY, DAY, 79.0, 12L, () -> 100.0)).isEqualTo(Verdict.PRICE_JUMP);
        assertThat(guard.check(KEY, DAY, 12_000.0, 13L, () -> 100.0)).isEqualTo(Verdict.PRICE_JUMP);
        assertThat(guard.check(KEY, DAY, 101.0, 14L, () -> 100.0)).isEqualTo(Verdict.OK);
        assertThat(guard.rejectedToday(KEY, DAY)).isEqualTo(3);
    }

    @Test
    @DisplayName("GIVEN a price just inside the band WHEN the next genuine price arrives THEN it is never locked out (ratio band)")
    void ratioBandCannotLockOutTheGenuinePrice() {
        assertThat(guard.check(KEY, DAY, 100.0, 1L, () -> 100.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check(KEY, DAY, 80.5, 2L, () -> 100.0)).isEqualTo(Verdict.OK);   // inside 0.8x
        assertThat(guard.check(KEY, DAY, 100.0, 3L, () -> 100.0)).isEqualTo(Verdict.OK);  // back at the real price
    }

    @Test
    @DisplayName("GIVEN the first tick of the day WHEN it is far from the previous close THEN rejected; when close is unknown THEN accepted")
    void firstTickUsesThePreviousCloseWhenKnown() {
        assertThat(guard.check("NSE|AAA", DAY, 5000.0, 1L, () -> 100.0)).isEqualTo(Verdict.PRICE_JUMP);
        assertThat(guard.check("NSE|AAA", DAY, 101.0, 2L, () -> 100.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check("NSE|BBB", DAY, 55.0, 1L, () -> null)).isEqualTo(Verdict.OK);
    }

    @Test
    @DisplayName("GIVEN a baseline exists WHEN checked again THEN the previous-close lookup is not called")
    void previousCloseIsLookedUpOnlyForTheFirstTick() {
        int[] calls = { 0 };
        guard.check(KEY, DAY, 100.0, 1L, () -> { calls[0]++; return 100.0; });
        guard.check(KEY, DAY, 101.0, 2L, () -> { calls[0]++; return 100.0; });
        guard.check(KEY, DAY, 102.0, 3L, () -> { calls[0]++; return 100.0; });
        assertThat(calls[0]).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN cumulative volume WHEN it is negative or goes backwards THEN rejected, equal is fine")
    void rejectsNegativeAndDecreasingVolume() {
        assertThat(guard.check(KEY, DAY, 100.0, 1_000L, () -> 100.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check(KEY, DAY, 100.0, 1_000L, () -> 100.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check(KEY, DAY, 100.0, -5L, () -> 100.0)).isEqualTo(Verdict.BAD_VOLUME);
        assertThat(guard.check(KEY, DAY, 100.0, 900L, () -> 100.0)).isEqualTo(Verdict.BAD_VOLUME);
        assertThat(guard.check(KEY, DAY, 100.0, 1_200L, () -> 100.0)).isEqualTo(Verdict.OK);
    }

    @Test
    @DisplayName("GIVEN one garbage huge volume WHEN genuine lower volumes keep coming THEN after 5 consistent readings the symbol recovers")
    void garbageVolumeCannotBlockTheSymbolForTheDay() {
        assertThat(guard.check(KEY, DAY, 100.0, 5_000L, () -> 100.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check(KEY, DAY, 100.0, 9_000_000_000L, () -> 100.0)).isEqualTo(Verdict.OK); // poisons
        for (long v = 5_100L; v < 5_400L; v += 100L) {
            assertThat(guard.check(KEY, DAY, 100.0, v, () -> 100.0)).isEqualTo(Verdict.BAD_VOLUME);
        }
        assertThat(guard.check(KEY, DAY, 100.0, 5_400L, () -> 100.0)).isEqualTo(Verdict.BAD_VOLUME);
        assertThat(guard.check(KEY, DAY, 100.0, 5_500L, () -> 100.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check(KEY, DAY, 100.0, 5_600L, () -> 100.0)).isEqualTo(Verdict.OK);
    }

    @Test
    @DisplayName("GIVEN a new day WHEN the first tick arrives THEN yesterday's baseline and volume are forgotten")
    void stateResetsEachDay() {
        assertThat(guard.check(KEY, DAY, 100.0, 9_000L, () -> 100.0)).isEqualTo(Verdict.OK);
        LocalDate next = DAY.plusDays(1);
        assertThat(guard.check(KEY, next, 110.0, 50L, () -> 100.0)).isEqualTo(Verdict.OK);
        assertThat(guard.rejectedToday(KEY, next)).isZero();
    }

    @Test
    @DisplayName("GIVEN INDIA VIX WHEN it jumps more than 25% THEN accepted (volatility index can legitimately spike)")
    void vixIsExemptFromTheJumpBand() {
        assertThat(guard.check("NSE|INDIA VIX", DAY, 12.0, 0L, () -> 12.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check("NSE|INDIA VIX", DAY, 17.0, 0L, () -> 12.0)).isEqualTo(Verdict.OK);
    }

    @Test
    @DisplayName("GIVEN index ticks with zero volume WHEN checked THEN accepted")
    void zeroVolumeIndexTicksAreFine() {
        assertThat(guard.check("NSE|NIFTY", DAY, 25_300.0, 0L, () -> 25_000.0)).isEqualTo(Verdict.OK);
        assertThat(guard.check("NSE|NIFTY", DAY, 25_310.0, 0L, () -> 25_000.0)).isEqualTo(Verdict.OK);
    }
}
