package com.trading.scanner.swing.broker;

import java.util.Locale;

/**
 * What a refusal means and what to do next. The broker's code and text are matched against keywords (the real Kotak codes can be added to the
 * code table below once they are known); a refusal that matches nothing is UNKNOWN and gets one more try, then the order is given up.
 */
public final class RejectPolicy {

    public enum Kind {
        /** The broker or the line was not ready (not connected, timeout, busy): the same order is sent again. */
        TRANSIENT,
        /** Not enough money or margin: the quantity is reduced and the order sent again. */
        FUNDS,
        /** The price was refused (outside the band, wrong tick): the limit is worked out again from a fresh quote. */
        PRICE,
        /** The quantity was refused (lot, freeze limit): this order is given up. */
        QUANTITY,
        /** The stock or the account may not trade it (suspended, banned, no permission): this order is given up. */
        BLOCKED,
        UNKNOWN
    }

    private RejectPolicy() {}

    public static Kind classify(String code, String message) {
        if (code != null && code.toUpperCase(Locale.ROOT).contains("STATUS_UNKNOWN")) return Kind.BLOCKED;       // never matched by words in its message: resending could double the position
        String text = ((code == null ? "" : code) + " " + (message == null ? "" : message)).toLowerCase(Locale.ROOT);
        if (any(text, "not connected", "not_connected", "timeout", "timed out", "session", "gateway", "unavailable", "network", "try again", "rate limit", "too many", "api_error", "connection", "no_quote")) return Kind.TRANSIENT;
        if (any(text, "insufficient", "fund", "margin", "balance", "no money")) return Kind.FUNDS;
        if (any(text, "quantity", "qty", "lot size", "freeze")) return Kind.QUANTITY;
        if (any(text, "price", "circuit", "band", "tick", "limit")) return Kind.PRICE;
        if (any(text, "blocked", "banned", "not allowed", "not permitted", "suspend", "rms", "permission", "status_unknown")) return Kind.BLOCKED;
        return Kind.UNKNOWN;
    }

    private static boolean any(String text, String... words) {
        for (String w : words) if (text.contains(w)) return true;
        return false;
    }
}
