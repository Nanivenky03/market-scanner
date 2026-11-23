package com.trading.scanner.service.data;

import java.time.LocalDate;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rejects corrupt live ticks before they can reach a candle, a stop-loss check or a target check.
 *
 * A tick is rejected when its price is not a usable number, when the cumulative day volume is negative
 * or goes backwards, or when the price is more than 25% above or below the last accepted price (or the
 * previous close, for the first tick of the day). The band is a ratio (0.8 to 1.25), so a bad price that
 * slipped inside the band can never make the next genuine price fall outside it. When neither a previous
 * close nor an accepted price exists, the first tick is accepted (such a symbol has no prior-day data and is
 * skipped by the daily context anyway). A volume
 * that stays below the high-water mark for {@link #VOLUME_REBASE_STREAK} consecutive, non-decreasing ticks
 * is taken as the new truth, so one garbage volume cannot block a symbol for the day.
 *
 * The guard only judges and remembers; the caller decides what a rejection means (log, repair, block).
 */
final class TickSanityGuard {

    static final double MAX_MOVE = 0.25;
    static final double MIN_PRICE = 1.0;
    static final double MAX_PRICE = 500_000.0;
    static final int VOLUME_REBASE_STREAK = 5;

    enum Verdict { OK, BAD_PRICE, BAD_VOLUME, PRICE_JUMP }

    private static final class State {
        LocalDate date;
        double lastPrice;          // last accepted price; 0 = none yet today
        long lastVolume;
        long lastRejectedVolume;
        int volumeStreak;
        int rejected;
    }

    private final ConcurrentHashMap<String, State> states = new ConcurrentHashMap<>();

    /**
     * @param key           exchange|symbol
     * @param previousClose looked up only when no baseline exists yet (first tick of the day); may return null
     */
    Verdict check(String key, LocalDate date, Double price, Long dayVolume,
            java.util.function.Supplier<Double> previousClose) {
        State state = states.computeIfAbsent(key, k -> new State());
        synchronized (state) {
            if (state.date == null || !state.date.equals(date)) {
                state.date = date;
                state.lastPrice = 0.0;
                state.lastVolume = 0L;
                state.lastRejectedVolume = 0L;
                state.volumeStreak = 0;
                state.rejected = 0;
            }

            if (price == null || price.isNaN() || price.isInfinite() || price < MIN_PRICE || price > MAX_PRICE) {
                state.rejected++;
                return Verdict.BAD_PRICE;
            }
            if (dayVolume != null && dayVolume < 0L) {
                state.rejected++;
                return Verdict.BAD_VOLUME;
            }

            if (dayVolume != null && dayVolume < state.lastVolume) {
                state.volumeStreak = dayVolume >= state.lastRejectedVolume ? state.volumeStreak + 1 : 1;
                state.lastRejectedVolume = dayVolume;
                if (state.volumeStreak < VOLUME_REBASE_STREAK) {
                    state.rejected++;
                    return Verdict.BAD_VOLUME;
                }
                state.lastVolume = dayVolume; // consistent lower readings: the earlier high value was the bad one
            }
            state.volumeStreak = 0;

            boolean checkJump = !key.endsWith("|INDIA VIX");

            if (state.lastPrice > 0.0) {
                if (checkJump && outOfBand(price, state.lastPrice)) {
                    state.rejected++;
                    return Verdict.PRICE_JUMP;
                }
            } else {
                // first tick of the day (or after a restart): judge it against the previous close when known
                Double close = previousClose != null ? previousClose.get() : null;
                if (checkJump && close != null && close >= MIN_PRICE && close <= MAX_PRICE
                        && outOfBand(price, close)) {
                    state.rejected++;
                    return Verdict.PRICE_JUMP;
                }
            }

            state.lastPrice = price;
            if (dayVolume != null) {
                state.lastVolume = Math.max(state.lastVolume, dayVolume);
            }
            return Verdict.OK;
        }
    }

    /** Ticks rejected for this key on the given day (bad price, bad volume or price jump). */
    int rejectedToday(String key, LocalDate date) {
        State state = states.get(key);
        if (state == null) {
            return 0;
        }
        synchronized (state) {
            return date.equals(state.date) ? state.rejected : 0;
        }
    }

    private static boolean outOfBand(double price, double reference) {
        double ratio = price / reference;
        return ratio > 1.0 + MAX_MOVE || ratio < 1.0 / (1.0 + MAX_MOVE);
    }

    void clear() {
        states.clear();
    }
}
