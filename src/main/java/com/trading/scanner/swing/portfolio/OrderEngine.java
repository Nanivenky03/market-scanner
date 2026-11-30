package com.trading.scanner.swing.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.scanner.swing.broker.Broker;
import com.trading.scanner.swing.broker.HistoricalBroker;
import com.trading.scanner.swing.broker.OrderExecutor;
import com.trading.scanner.swing.broker.QuoteSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Turns the signals of the last evening's run into trades, in the order the owner fixed, in three STAGES that each run in their own time window:
 * 1. exits first (strategy exits, partial exits and the owner's manual exits);
 * 2. entries in rank order, each at most the configured share of the account value, never less than the minimum order, never a top-up;
 *    when cash is short ONE parking-ETF sale funds all the entries the money can pay for;
 * 3. idle cash above the buffer goes into the parking ETF, always last.
 * Every order of a stage is sent through a {@link Broker}, ONE AT A TIME, and the next one starts only when the broker has reported the final state of the
 * last (see {@link OrderExecutor}: partial fills are completed inside the price cap, refusals are read and retried). Paper and real money run exactly this
 * code; they differ only in the broker. The replay and the settlement on NSE files use the same stages with a broker that fills everything at once.
 * Every fill is booked as it comes: quantity and price into trade_execution, cash into the ledger, the position moved. A signal's orders live for one
 * day only: closeDay expires what is left. A missing price, a price-band lock or too little money never forces a trade.
 */
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class OrderEngine {

    /** One day of one stock: raw open, high, low, close, the price to trade at (the day's average traded price, or the live price), and the previous close on the same (adjusted) share basis. */
    public record Bar(double open, double high, double low, double close, double vwap, double prevClose) {
        boolean usable() { return open > 0 && vwap > 0 && prevClose > 0; }
        boolean flat() { return open == high && high == low && low == close; }
        /** A flat bar after a gap of 4.5% or more is a price-band lock where retail cannot trade (research rule). */
        boolean lockedUp() { return flat() && open / prevClose - 1 >= LOCK_MOVE; }
        boolean lockedDown() { return flat() && open / prevClose - 1 <= -LOCK_MOVE; }
    }

    public interface DayPrices { Map<String, Bar> bars(Collection<String> symbols); }

    public record DayResult(int sells, int buys, int parkOrders, List<String> notes) {}

    /** What a stage needs: where orders go, where prices come from, the retry rules, and when the stage window ends. quotes may be null (the replay has no live quotes). */
    public record Session(Broker broker, DayPrices prices, QuoteSource quotes, OrderExecutor executor, BooleanSupplier expired) {}

    private record Pos(long positionId, long securityId, String symbol, long qty, boolean etf) {}
    private record Cand(long signalId, long securityId, String symbol, Bar bar, double unit) {}
    private record Params(double fraction, double minFraction, double minOrder, double parkBuffer, double parkMin, double sameDayUsable, int blockDays) {}
    private record Placed(long id, String ref) {}

    static final double ETF_SLIPPAGE = 0.0003, LOCK_MOVE = 0.045;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final DeliveryChargeCalculator charges = DeliveryChargeCalculator.kotak();
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public OrderEngine(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    public OrderEngine(JdbcTemplate jdbc) {
        this(jdbc, new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource())));
    }

    private static double round2(double v) { return Math.round(v * 100) / 100.0; }

    // ------------------------------------------------------------------ money and owner actions

    /** Serialises everything that changes one portfolio (the booking of a fill, deposits, withdrawals, manual exits, owner decisions): the row lock is held until the transaction ends. */
    private void lock(long portfolioId) {
        jdbc.queryForList("SELECT portfolio_id FROM swing.portfolio WHERE portfolio_id = ? FOR UPDATE", Long.class, portfolioId);
    }

    public double cash(long portfolioId) {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount), 0)::float8 FROM swing.sim_cash_ledger WHERE portfolio_id = ?", Double.class, portfolioId);
    }

    /** Cash that can pay for purchases on the given day: everything except the part of recent sale credits that is still locked. */
    public double usableCash(long portfolioId, LocalDate day) {
        return jdbc.queryForObject("SELECT (COALESCE(sum(amount), 0) - COALESCE(sum(locked_amount) FILTER (WHERE locked_until > ?), 0))::float8 FROM swing.sim_cash_ledger WHERE portfolio_id = ?", Double.class, Date.valueOf(day), portfolioId);
    }

    /** New capital. It is used by the next trading day's run; nothing is bought in the middle of the day. */
    @Transactional
    public void deposit(long portfolioId, BigDecimal amount, LocalDate day, String note) {
        if (amount == null || amount.signum() <= 0) throw new IllegalArgumentException("deposit must be positive");
        lock(portfolioId);
        jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount, note) VALUES (?,?,'DEPOSIT',?,?)", portfolioId, Date.valueOf(day), amount, note);
    }

    /** A new paper portfolio for a strategy, with its starting capital as the first cash entry. The parking ETF must already be known from the loaded prices. */
    @Transactional
    public long createPaperPortfolio(String strategyCode, String name, BigDecimal capital, String parkingSymbol, LocalDate day) {
        if (name == null || name.isBlank() || capital == null || capital.signum() <= 0) throw new IllegalArgumentException("a name and a positive capital are required");
        long strategy = jdbc.queryForList("SELECT strategy_id FROM swing.strategy_config WHERE strategy_code = ?", Long.class, strategyCode).stream().findFirst().orElseThrow(() -> new IllegalArgumentException("unknown strategy " + strategyCode));
        long parking = jdbc.queryForList("SELECT security_id FROM swing.symbol_config WHERE current_symbol = ? AND security_type = 'ETF'", Long.class, parkingSymbol).stream().findFirst().orElseThrow(() -> new IllegalArgumentException("unknown parking ETF " + parkingSymbol));
        if (jdbc.queryForObject("SELECT count(*) FROM swing.portfolio WHERE portfolio_name = ?", Integer.class, name) > 0) throw new IllegalArgumentException("a portfolio named " + name + " already exists");
        long id = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date, parking_security_id) VALUES (?,?,'PAPER',?,?,?) RETURNING portfolio_id", Long.class, strategy, name, capital, Date.valueOf(day), parking);
        deposit(id, capital, day, "starting capital");
        return id;
    }

    /** Takes money out of usable cash only; it never sells anything to raise it. */
    @Transactional
    public void withdraw(long portfolioId, BigDecimal amount, LocalDate day, String note) {
        lock(portfolioId);
        if (amount == null || amount.signum() <= 0 || amount.doubleValue() > usableCash(portfolioId, day)) throw new IllegalArgumentException("withdrawal must be positive and no more than the usable cash");
        jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount, note) VALUES (?,?,'WITHDRAWAL',?,?)", portfolioId, Date.valueOf(day), amount.negate(), note);
    }

    /**
     * The owner wants out of a stock (news, fundamentals). Plans a full sale for the next day's exit stage and blocks buying the stock
     * again for the configured days so the strategy does not buy it straight back. Asking twice gives the same order. Returns the order id.
     */
    @Transactional
    public long requestManualExit(long portfolioId, String symbol, String reason, LocalDate today) {
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("a reason is required for a manual exit");
        lock(portfolioId);
        Pos p = openPositions(portfolioId).stream().filter(x -> x.symbol().equals(symbol)).findFirst().orElseThrow(() -> new IllegalArgumentException("no open position in " + symbol));
        if (p.etf()) throw new IllegalArgumentException(symbol + " is the parking ETF, not a strategy position");
        jdbc.update("INSERT INTO swing.sim_trade_block (portfolio_id, security_id, blocked_until, block_reason) VALUES (?,?,?,?) ON CONFLICT (portfolio_id, security_id) DO UPDATE SET blocked_until = excluded.blocked_until, block_reason = excluded.block_reason",
                portfolioId, p.securityId(), Date.valueOf(today.plusDays(params(portfolioId).blockDays())), "manual exit: " + reason);
        String ref = "P" + portfolioId + ":" + today + ":" + symbol + ":SELL:MANUAL";
        jdbc.update("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status, order_note) VALUES (?,?,'SELL','MANUAL_EXIT',?,?,?,'PLANNED',?) ON CONFLICT (client_ref) DO NOTHING",
                portfolioId, p.securityId(), Date.valueOf(today), p.qty(), ref, reason);
        return jdbc.queryForObject("SELECT order_id FROM swing.sim_trade_order WHERE client_ref = ?", Long.class, ref);
    }

    @Transactional
    public void clearBlock(long portfolioId, String symbol) {
        lock(portfolioId);
        jdbc.update("DELETE FROM swing.sim_trade_block WHERE portfolio_id = ? AND security_id = (SELECT security_id FROM swing.symbol_config WHERE current_symbol = ?)", portfolioId, symbol);
    }

    // ------------------------------------------------------------------ sessions: where prices and orders come from

    /** The replay and the settlement on NSE files: prices from the day's file, every order fills at once. */
    public Session historicalSession(DayPrices prices) {
        return new Session(new HistoricalBroker(this::slippage), prices, null, OrderExecutor.historical(), () -> false);
    }

    /** The live day: prices from the quote source, orders through the given broker (paper or real), one at a time, until the window ends. */
    public Session liveSession(LocalDate day, Broker broker, QuoteSource quotes, OrderExecutor executor, BooleanSupplier windowEnded) {
        return new Session(broker, liveBars(day, quotes), quotes, executor, windowEnded);
    }

    /** The slippage model: a liquid ETF 0.03%, a stock by its 60-day average turnover. */
    public double slippage(long securityId, boolean etf) {
        return etf ? ETF_SLIPPAGE : DeliveryChargeCalculator.slippage(avgTurnover(securityId));
    }

    /** Bars from live quotes: the live price stands for the open and for the average price (it is the price we can trade at now); the previous close is the adjusted one from our own prices. */
    DayPrices liveBars(LocalDate day, QuoteSource quotes) {
        return symbols -> {
            Map<String, Bar> out = new HashMap<>();
            var live = quotes.quotes(symbols);
            for (String symbol : symbols) {
                QuoteSource.Quote q = live.get(symbol);
                if (q == null || q.ltp() <= 0) continue;
                double prev = jdbc.queryForList("SELECT p.close_price::float8 FROM swing.daily_stock_prices p JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = ? AND p.trade_date < ? ORDER BY p.trade_date DESC LIMIT 1",
                        Double.class, symbol, Date.valueOf(day)).stream().findFirst().orElse(0.0);
                double high = Math.max(q.high(), q.ltp()), low = q.low() > 0 ? Math.min(q.low(), q.ltp()) : q.ltp();
                out.put(symbol, new Bar(q.ltp(), high, low, q.ltp(), q.ltp(), prev));
            }
            return out;
        };
    }

    // ------------------------------------------------------------------ the whole day at once (replay and settlement on NSE files)

    /** Settles a day with the NSE file of that day (paper trading on history). */
    @Transactional
    public DayResult runPaperDay(long portfolioId, LocalDate day, LocalDate signalDate) {
        return runDay(portfolioId, day, signalDate, symbols -> nseBars(day, symbols));
    }

    /**
     * One whole day for a portfolio on historical prices: the three stages and the end of the day, in the order of a live day, every order filled at once.
     * signalDate is the business date of the evening run whose signals are traded; without a COMPLETED run for it no strategy signal is traded (fail
     * closed), but the owner's manual exits still are.
     */
    @Transactional
    public DayResult runDay(long portfolioId, LocalDate day, LocalDate signalDate, DayPrices prices) {
        if (!"PAPER".equals(portfolio(portfolioId).get("trading_mode"))) throw new IllegalStateException("portfolio " + portfolioId + " is LIVE: no broker is connected");
        Session s = historicalSession(prices);
        DayResult exits = exitStage(portfolioId, day, signalDate, s);
        DayResult entries = entryStage(portfolioId, day, signalDate, s);
        DayResult park = parkStage(portfolioId, day, s);
        closeDay(portfolioId, signalDate);
        List<String> notes = new ArrayList<>(exits.notes());
        notes.addAll(entries.notes());
        notes.addAll(park.notes());
        return new DayResult(exits.sells(), entries.buys(), entries.parkOrders() + park.parkOrders(), notes);
    }

    // ------------------------------------------------------------------ the stages

    private Map<String, Object> portfolio(long portfolioId) {
        return jdbc.queryForMap("SELECT trading_mode, parking_security_id FROM swing.portfolio WHERE portfolio_id = ? AND portfolio_status = 'ACTIVE'", portfolioId);
    }

    private Long completedRun(long portfolioId, LocalDate signalDate) {
        var run = jdbc.queryForList("SELECT run_id FROM swing.strategy_run WHERE portfolio_id = ? AND business_date = ? AND run_status = 'COMPLETED'", Long.class, portfolioId, Date.valueOf(signalDate));
        return run.isEmpty() ? null : run.get(0);
    }

    private Params params(long portfolioId) {
        try {
            JsonNode r = json.readTree(jdbc.queryForObject("SELECT s.rules_json::text FROM swing.portfolio p JOIN swing.strategy_config s USING (strategy_id) WHERE p.portfolio_id = ?", String.class, portfolioId));
            return new Params(r.path("position_fraction").asDouble(0.10), r.path("min_position_fraction").asDouble(0.002), r.path("min_order_value").asDouble(2000), r.path("park_buffer").asDouble(0.002),
                    r.path("park_min").asDouble(1000), r.path("same_day_sale_usable").asDouble(1.0), r.path("block_calendar_days").asInt(45));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("strategy rules are not valid JSON", e);
        }
    }

    private List<Pos> openPositions(long portfolioId) {
        return jdbc.query("SELECT p.position_id, p.security_id, c.current_symbol, p.quantity, c.security_type FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE p.portfolio_id = ? AND p.position_status = 'OPEN'",
                (rs, i) -> new Pos(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getLong(4), "ETF".equals(rs.getString(5))), portfolioId);
    }

    private String parkSymbol(Map<String, Object> port) {
        Long parkId = port.get("parking_security_id") == null ? null : ((Number) port.get("parking_security_id")).longValue();
        return parkId == null ? null : jdbc.queryForObject("SELECT current_symbol FROM swing.symbol_config WHERE security_id = ?", String.class, parkId);
    }

    /** Stage 1: plans the exit orders from the last completed run, then sells, one order at a time. */
    public DayResult exitStage(long portfolioId, LocalDate day, LocalDate signalDate, Session s) {
        portfolio(portfolioId);
        Params prm = params(portfolioId);
        List<String> notes = new ArrayList<>();
        Long runId = completedRun(portfolioId, signalDate);
        if (runId == null) notes.add("no completed signal run for " + signalDate + ": strategy signals are not traded");
        else tx.executeWithoutResult(t -> {
            lock(portfolioId);
            jdbc.update("UPDATE swing.strategy_signal SET signal_status = 'CANCELLED', status_reason = 'SUPERSEDED' WHERE signal_status = 'PLANNED' AND run_id IN (SELECT run_id FROM swing.strategy_run WHERE portfolio_id = ? AND business_date < ?)", portfolioId, Date.valueOf(signalDate));
            jdbc.update("UPDATE swing.sim_trade_order o SET order_status = 'CANCELLED', updated_at = now() FROM swing.strategy_signal s JOIN swing.strategy_run r USING (run_id) WHERE o.signal_id = s.signal_id AND o.portfolio_id = ? AND o.order_status = 'PLANNED' AND r.business_date < ?", portfolioId, Date.valueOf(signalDate));
            planExitOrders(portfolioId, runId, signalDate, day);
        });
        Set<String> wanted = new HashSet<>();
        openPositions(portfolioId).forEach(p -> wanted.add(p.symbol()));
        Map<String, Bar> bars = wanted.isEmpty() ? Map.of() : s.prices().bars(wanted);
        int sells = exits(portfolioId, day, bars, prm, notes, s);
        return new DayResult(sells, 0, 0, notes);
    }

    /** Stage 2: buys the entry signals in rank order, one order at a time; one parking-ETF sale funds them when cash is short. */
    public DayResult entryStage(long portfolioId, LocalDate day, LocalDate signalDate, Session s) {
        var port = portfolio(portfolioId);
        Params prm = params(portfolioId);
        List<String> notes = new ArrayList<>();
        Long runId = completedRun(portfolioId, signalDate);
        var entries = runId == null ? List.<Map<String, Object>>of() : jdbc.queryForList("SELECT s.signal_id, s.security_id, c.current_symbol AS symbol FROM swing.strategy_signal s JOIN swing.symbol_config c USING (security_id) "
                + "WHERE s.run_id = ? AND s.signal_type = 'ENTRY' AND s.signal_status = 'PLANNED' ORDER BY s.rank_no", runId);
        if (entries.isEmpty()) return new DayResult(0, 0, 0, notes);
        Long parkId = port.get("parking_security_id") == null ? null : ((Number) port.get("parking_security_id")).longValue();
        String parkSymbol = parkSymbol(port);
        Set<String> wanted = new HashSet<>();
        openPositions(portfolioId).forEach(p -> wanted.add(p.symbol()));
        entries.forEach(e -> wanted.add((String) e.get("symbol")));
        if (parkSymbol != null) wanted.add(parkSymbol);
        Map<String, Bar> bars = s.prices().bars(wanted);
        int[] bought = entries(portfolioId, day, entries, bars, prm, parkId, parkSymbol, notes, s);
        return new DayResult(0, bought[0], bought[1], notes);
    }

    /** Stage 3: idle usable cash above the buffer goes into the parking ETF. */
    public DayResult parkStage(long portfolioId, LocalDate day, Session s) {
        var port = portfolio(portfolioId);
        Params prm = params(portfolioId);
        List<String> notes = new ArrayList<>();
        Long parkId = port.get("parking_security_id") == null ? null : ((Number) port.get("parking_security_id")).longValue();
        String parkSymbol = parkSymbol(port);
        if (parkSymbol == null) return new DayResult(0, 0, 0, notes);
        Set<String> wanted = new HashSet<>();
        openPositions(portfolioId).forEach(p -> wanted.add(p.symbol()));
        wanted.add(parkSymbol);
        int parked = park(portfolioId, day, s.prices().bars(wanted), prm, parkId, parkSymbol, notes, s);
        return new DayResult(0, 0, parked, notes);
    }

    /** The end of the day: what the strategy planned and could not do expires (signals live one day). The owner's manual orders have no signal and wait for tomorrow. */
    public void closeDay(long portfolioId, LocalDate signalDate) {
        Long runId = completedRun(portfolioId, signalDate);
        if (runId == null) return;
        tx.executeWithoutResult(t -> {
            lock(portfolioId);
            jdbc.update("UPDATE swing.strategy_signal SET signal_status = 'CANCELLED', status_reason = 'EXPIRED_UNFILLED' WHERE run_id = ? AND signal_status = 'PLANNED'", runId);
            jdbc.update("UPDATE swing.sim_trade_order SET order_status = 'CANCELLED', updated_at = now() WHERE portfolio_id = ? AND signal_id IS NOT NULL AND order_status = 'PLANNED'", portfolioId);
        });
    }

    /**
     * Real money: a bonus, split or consolidation moves the share count only when the broker has credited the new shares. This morning check compares each position that waits
     * for such a credit with the broker's holdings and, once the shares show, sets the quantity (so the exit stage can sell them: an exit signal that persists simply sells
     * them as they arrive). A credit still missing after ten days is reported. Returns the messages (empty for a paper broker, which has no holdings).
     */
    public List<String> reconcileCredits(long portfolioId, Broker broker, LocalDate day) {
        List<String> out = new ArrayList<>();
        for (var p : jdbc.queryForList("SELECT p.position_id, c.current_symbol AS symbol, p.quantity, (p.stage_state->>'credit_expected')::bigint AS expected, "
                + "(SELECT min(e.event_date) FROM swing.sim_position_event e WHERE e.position_id = p.position_id AND e.note LIKE '%waiting for the broker%') AS since "
                + "FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE p.portfolio_id = ? AND p.position_status = 'OPEN' AND jsonb_exists(p.stage_state, 'credit_expected')", portfolioId)) {
            String symbol = (String) p.get("symbol");
            long id = ((Number) p.get("position_id")).longValue(), expected = ((Number) p.get("expected")).longValue(), held = ((Number) p.get("quantity")).longValue();
            var shown = broker.holdings(symbol);
            if (shown.isPresent() && shown.getAsLong() >= expected) {
                long now = shown.getAsLong();
                tx.executeWithoutResult(t -> {
                    lock(portfolioId);
                    jdbc.update("UPDATE swing.sim_position SET quantity = ?, stage_state = stage_state - 'credit_expected' WHERE position_id = ?", now, id);
                    jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after, note) SELECT ?, ?, 'CORPORATE_ACTION', ?, ?, average_cost, ? FROM swing.sim_position WHERE position_id = ?",
                            id, Date.valueOf(day), now - held, now, "the broker credited the new shares: " + now + " held", id);
                });
                out.add(symbol + ": the new shares are credited, " + now + " held");
            } else if (p.get("since") != null && ((Date) p.get("since")).toLocalDate().plusDays(10).isBefore(day)) {
                out.add(symbol + ": the new shares (" + expected + " expected) are still not credited after ten days: check with the broker");
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ the owner's own orders (from the screen)

    /** What became of an order the owner placed: status is FILLED, PARTIAL, REJECTED or CANCELLED. */
    public record ManualResult(long orderId, String status, long filled, double averagePrice, String note) {}

    /**
     * An order the owner places by hand (buy something new, add to a holding, sell all or part of one) goes through the same broker, the same one-order-at-a-time
     * retry rules and the same bookkeeping as the strategy's orders, so it costs no broker commission like an order sent through the API. limitPrice null
     * means the plan price plus the cap for a buy and a market order for a sale. A full sale blocks buying the stock back for the configured days, as a manual exit does.
     */
    public ManualResult manualOrder(long portfolioId, LocalDate day, String symbol, String side, long quantity, Double limitPrice, Session s) {
        portfolio(portfolioId);
        if (!"BUY".equals(side) && !"SELL".equals(side)) throw new IllegalArgumentException("side must be BUY or SELL");
        if (quantity <= 0) throw new IllegalArgumentException("the quantity must be positive");
        if (limitPrice != null && limitPrice <= 0) throw new IllegalArgumentException("the limit price must be positive");
        var sec = jdbc.queryForList("SELECT security_id, security_type FROM swing.symbol_config WHERE current_symbol = ?", symbol);
        if (sec.isEmpty()) throw new IllegalArgumentException("unknown symbol " + symbol);
        long securityId = ((Number) sec.get(0).get("security_id")).longValue();
        boolean etf = "ETF".equals(sec.get(0).get("security_type")), buy = "BUY".equals(side);
        Params prm = params(portfolioId);
        Bar bar = s.prices().bars(List.of(symbol)).get(symbol);
        if (bar == null || !bar.usable()) throw new IllegalArgumentException("no live price for " + symbol + " right now");
        long held = jdbc.queryForList("SELECT quantity FROM swing.sim_position WHERE portfolio_id = ? AND security_id = ? AND position_status = 'OPEN'", Long.class, portfolioId, securityId).stream().findFirst().orElse(0L);
        if (!buy && quantity > held) throw new IllegalArgumentException("you hold " + held + " of " + symbol + ", not " + quantity);
        if (buy) {
            double worst = limitPrice != null ? limitPrice : bar.vwap() * (1 + Math.max(slippage(securityId, etf), s.executor().cap(etf)));
            double need = quantity * worst * 1.0006 + (etf ? charges.etfBuy(quantity * worst) : charges.buy(quantity * worst));
            Double available = effectiveCash(portfolioId, day, s);
            if (available == null) throw new IllegalArgumentException("the broker's funds could not be read: no order is sent on a guess");
            if (need > available) throw new IllegalArgumentException("not enough usable cash: " + round2(need) + " needed, " + round2(available) + " available (sell the parking ETF first or add money)");
        }
        if (s.broker().hasOpenOrder(symbol)) throw new IllegalArgumentException(symbol + " already has an open order at the broker: wait for it to finish or cancel it there");
        int n = jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order WHERE portfolio_id = ? AND client_ref LIKE ?", Integer.class, portfolioId, "P" + portfolioId + ":" + day + ":" + symbol + ":" + side + ":UI:%") + 1;
        String ref = "P" + portfolioId + ":" + day + ":" + symbol + ":" + side + ":UI:" + n;
        long orderId = jdbc.queryForObject("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, limit_price, client_ref, order_status, order_note) VALUES (?,?,?,?,?,?,?,?,'PLANNED','placed from the screen') RETURNING order_id",
                Long.class, portfolioId, securityId, side, buy ? "MANUAL_BUY" : "MANUAL_SELL", Date.valueOf(day), quantity, limitPrice, ref);
        var out = s.executor().run(s.broker(), new Broker.Request(ref, securityId, symbol, side, quantity, limitPrice, bar.vwap(), etf), s.quotes(), s.expired());
        tx.executeWithoutResult(t -> {
            lock(portfolioId);
            if (out.filled() == 0) { finishUnfilled(orderId, out, false); return; }
            recordFills(orderId, portfolioId, side, out, bar.vwap(), etf, day, prm.sameDayUsable());
            var existing = jdbc.queryForList("SELECT position_id, quantity, average_cost::float8 AS avg FROM swing.sim_position WHERE portfolio_id = ? AND security_id = ? AND position_status = 'OPEN'", portfolioId, securityId);
            if (buy) {
                double price = out.averagePrice();
                long positionId, total;
                if (existing.isEmpty()) {
                    total = out.filled();
                    positionId = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on, strategy_sell_hold_until) VALUES (?,?,'OPEN',?,?,?,?) RETURNING position_id", Long.class, portfolioId, securityId, out.filled(), Math.round(price * 10000) / 10000.0, Date.valueOf(day),
                            etf ? null : Date.valueOf(day.plusDays(prm.blockDays())));        // a stock the owner buys is not sold by the strategy for the same days a sold stock is not bought back
                } else {
                    positionId = ((Number) existing.get(0).get("position_id")).longValue();
                    long old = ((Number) existing.get(0).get("quantity")).longValue();
                    total = old + out.filled();
                    jdbc.update("UPDATE swing.sim_position SET quantity = ?, average_cost = ? WHERE position_id = ?", total, (old * ((Number) existing.get(0).get("avg")).doubleValue() + out.filled() * price) / total, positionId);
                }
                jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after, execution_id) SELECT ?, ?, 'BUY', ?, ?, average_cost, (SELECT max(execution_id) FROM swing.sim_trade_execution WHERE order_id = ?) FROM swing.sim_position WHERE position_id = ?",
                        positionId, Date.valueOf(day), out.filled(), total, orderId, positionId);
            } else {
                long positionId = ((Number) existing.get(0).get("position_id")).longValue();
                reducePosition(positionId, out.filled(), held, orderId, day);
                if (out.filled() == held && !etf) jdbc.update("INSERT INTO swing.sim_trade_block (portfolio_id, security_id, blocked_until, block_reason) VALUES (?,?,?,?) ON CONFLICT (portfolio_id, security_id) DO UPDATE SET blocked_until = excluded.blocked_until, block_reason = excluded.block_reason",
                        portfolioId, securityId, Date.valueOf(day.plusDays(prm.blockDays())), "sold from the screen");
            }
        });
        return new ManualResult(orderId, out.status(), out.filled(), out.filled() == 0 ? 0 : Math.round(out.averagePrice() * 100) / 100.0, out.note());
    }

    private void planExitOrders(long portfolioId, long runId, LocalDate signalDate, LocalDate day) {
        jdbc.update("INSERT INTO swing.sim_trade_order (portfolio_id, signal_id, security_id, side, order_purpose, planned_for_date, quantity, exit_fraction, client_ref, order_status) "
                + "SELECT ?, s.signal_id, s.security_id, 'SELL', s.signal_type, ?, GREATEST(1, CASE WHEN s.signal_type = 'PARTIAL_EXIT' THEN round(p.quantity * s.exit_fraction) ELSE p.quantity END)::bigint, "
                + "CASE WHEN s.signal_type = 'PARTIAL_EXIT' THEN s.exit_fraction END, "
                + "'P' || ? || ':' || ?::text || ':' || c.current_symbol || ':SELL:' || s.signal_type || ':' || s.reason_code, 'PLANNED' "
                + "FROM swing.strategy_signal s JOIN swing.sim_position p ON p.portfolio_id = ? AND p.security_id = s.security_id AND p.position_status = 'OPEN' AND NOT p.auto_sell_locked AND (p.strategy_sell_hold_until IS NULL OR p.strategy_sell_hold_until <= ?) JOIN swing.symbol_config c ON c.security_id = s.security_id "
                + "WHERE s.run_id = ? AND s.signal_type IN ('EXIT', 'PARTIAL_EXIT') AND s.signal_status = 'PLANNED' ON CONFLICT (client_ref) DO NOTHING",
                portfolioId, Date.valueOf(day), portfolioId, Date.valueOf(signalDate), portfolioId, Date.valueOf(day), runId);
        jdbc.update("UPDATE swing.strategy_signal s SET signal_status = 'SKIPPED', status_reason = 'NO_OPEN_POSITION' WHERE s.run_id = ? AND s.signal_type IN ('EXIT', 'PARTIAL_EXIT') AND s.signal_status = 'PLANNED' "
                + "AND NOT EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.portfolio_id = ? AND p.security_id = s.security_id AND p.position_status = 'OPEN')", runId, portfolioId);
        jdbc.update("UPDATE swing.strategy_signal s SET signal_status = 'SKIPPED', status_reason = 'LOCKED_BY_OWNER' WHERE s.run_id = ? AND s.signal_type IN ('EXIT', 'PARTIAL_EXIT') AND s.signal_status = 'PLANNED' "
                + "AND EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.portfolio_id = ? AND p.security_id = s.security_id AND p.position_status = 'OPEN' AND p.auto_sell_locked)", runId, portfolioId);
        jdbc.update("UPDATE swing.strategy_signal s SET signal_status = 'SKIPPED', status_reason = 'NEW_MANUAL_BUY' WHERE s.run_id = ? AND s.signal_type IN ('EXIT', 'PARTIAL_EXIT') AND s.signal_status = 'PLANNED' "
                + "AND EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.portfolio_id = ? AND p.security_id = s.security_id AND p.position_status = 'OPEN' AND p.strategy_sell_hold_until > ?)", runId, portfolioId, Date.valueOf(day));
    }

    /** Locks or unlocks a stock holding: while locked the strategy sells nothing of it (the owner's own orders still work). */
    @Transactional
    public void setAutoSellLock(long portfolioId, String symbol, boolean locked) {
        lock(portfolioId);
        Pos p = openPositions(portfolioId).stream().filter(x -> x.symbol().equals(symbol)).findFirst().orElseThrow(() -> new IllegalArgumentException("no open position in " + symbol));
        if (p.etf()) throw new IllegalArgumentException(symbol + " is the parking ETF, not a strategy position");
        jdbc.update("UPDATE swing.sim_position SET auto_sell_locked = ? WHERE portfolio_id = ? AND security_id = ? AND position_status = 'OPEN'", locked, portfolioId, p.securityId());
    }

    // ------------------------------------------------------------------ 1. exits

    private int exits(long portfolioId, LocalDate day, Map<String, Bar> bars, Params prm, List<String> notes, Session s) {
        var orders = jdbc.queryForList("SELECT o.order_id, o.signal_id, o.security_id, o.quantity, o.exit_fraction, o.client_ref, o.order_purpose, c.current_symbol AS symbol, p.position_id, p.quantity AS held, c.security_type FROM swing.sim_trade_order o "
                + "JOIN swing.symbol_config c USING (security_id) JOIN swing.sim_position p ON p.portfolio_id = o.portfolio_id AND p.security_id = o.security_id AND p.position_status = 'OPEN' "
                + "WHERE o.portfolio_id = ? AND o.side = 'SELL' AND o.order_status = 'PLANNED' AND o.order_purpose IN ('EXIT', 'PARTIAL_EXIT', 'MANUAL_EXIT') AND (o.order_purpose = 'MANUAL_EXIT' OR (NOT p.auto_sell_locked AND (p.strategy_sell_hold_until IS NULL OR p.strategy_sell_hold_until <= ?))) ORDER BY o.order_id", portfolioId, Date.valueOf(day));
        int done = 0;
        for (var o : orders) {
            if (s.expired().getAsBoolean()) { notes.add("the exit window ended: the remaining sales wait"); break; }
            String symbol = (String) o.get("symbol");
            Bar bar = bars.get(symbol);
            if (bar == null || !bar.usable()) { notes.add("no usable price for " + symbol + ": sale waits"); continue; }
            if (bar.lockedDown()) { notes.add(symbol + " is locked down: sale waits"); continue; }
            long held = jdbc.queryForObject("SELECT quantity FROM swing.sim_position WHERE position_id = ?", Long.class, o.get("position_id"));
            long orderId = ((Number) o.get("order_id")).longValue(), positionId = ((Number) o.get("position_id")).longValue(), securityId = ((Number) o.get("security_id")).longValue();
            if (held <= 0) { jdbc.update("UPDATE swing.sim_trade_order SET order_status = 'CANCELLED', updated_at = now() WHERE order_id = ?", orderId); continue; }
            Double fraction = o.get("exit_fraction") == null ? null : ((Number) o.get("exit_fraction")).doubleValue();
            long qty = fraction == null ? held : Math.max(1, Math.min(held, Math.round(held * fraction)));
            var shown = s.broker().holdings(symbol);
            if (shown.isPresent() && shown.getAsLong() < qty) {              // only what the broker shows can be sold (shares of a bonus or split not yet credited are sold when they arrive)
                if (shown.getAsLong() <= 0) { notes.add(symbol + ": the broker shows no shares to sell (credit pending?): the sale waits"); continue; }
                notes.add(symbol + ": the broker shows " + shown.getAsLong() + " of " + qty + " shares: those are sold now, the rest when it is credited");
                qty = shown.getAsLong();
            }
            jdbc.update("UPDATE swing.sim_trade_order SET quantity = ? WHERE order_id = ?", qty, orderId);
            if (s.broker().hasOpenOrder(symbol)) { notes.add(symbol + " already has an open order at the broker: the sale waits"); continue; }
            var out = s.executor().run(s.broker(), new Broker.Request((String) o.get("client_ref"), securityId, symbol, "SELL", qty, null, bar.open(), false), s.quotes(), s.expired());
            boolean manual = "MANUAL_EXIT".equals(o.get("order_purpose"));
            Object signalId = o.get("signal_id");
            boolean[] sold = {false};
            tx.executeWithoutResult(t -> {
                lock(portfolioId);
                if (out.filled() > 0) {
                    recordFills(orderId, portfolioId, "SELL", out, bar.open(), false, day, prm.sameDayUsable());
                    reducePosition(positionId, out.filled(), held, orderId, day);
                    if (signalId != null) {
                        jdbc.update("UPDATE swing.strategy_signal SET signal_status = 'EXECUTED' WHERE signal_id = ?", signalId);
                        jdbc.update("UPDATE swing.sim_position SET stage_state = stage_state || COALESCE((SELECT stage_update FROM swing.strategy_signal WHERE signal_id = ?), '{}'::jsonb) WHERE position_id = ?", signalId, positionId);
                    }
                    sold[0] = true;
                } else {
                    finishUnfilled(orderId, out, manual);
                }
            });
            if (sold[0]) done++;
            if (out.filled() < qty) notes.add(symbol + ": sold " + out.filled() + " of " + qty + (out.note() == null ? "" : " (" + out.note() + ")"));
        }
        return done;
    }

    // ------------------------------------------------------------------ 2. entries

    private int[] entries(long portfolioId, LocalDate day, List<Map<String, Object>> entries, Map<String, Bar> bars, Params prm, Long parkId, String parkSymbol, List<String> notes, Session s) {
        Set<Long> held = new HashSet<>();
        openPositions(portfolioId).forEach(p -> held.add(p.securityId()));
        List<Cand> cands = new ArrayList<>();
        double stockCap = s.executor().cap(false);
        for (var e : entries) {
            long securityId = ((Number) e.get("security_id")).longValue(), signalId = ((Number) e.get("signal_id")).longValue();
            String symbol = (String) e.get("symbol");
            if (held.contains(securityId)) { skip(signalId, "ALREADY_HELD"); continue; }
            if (jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_block WHERE portfolio_id = ? AND security_id = ? AND blocked_until >= ?", Integer.class, portfolioId, securityId, Date.valueOf(day)) > 0) { skip(signalId, "BLOCKED_BY_OWNER"); continue; }
            Bar bar = bars.get(symbol);
            if (bar == null || !bar.usable()) { notes.add("no usable price for " + symbol + ": not bought today"); continue; }
            if (bar.lockedUp()) { notes.add(symbol + " is locked up: not bought today"); continue; }
            cands.add(new Cand(signalId, securityId, symbol, bar, bar.vwap() * (1 + Math.max(slippage(securityId, false), stockCap))));
        }
        int bought = 0, etfOrders = 0;
        if (cands.isEmpty()) return new int[]{0, 0};
        double equity = equity(portfolioId, day, bars), target = prm.fraction() * equity, minOrder = Math.max(prm.minOrder(), prm.minFraction() * equity);

        Pos etf = parkSymbol == null ? null : openPositions(portfolioId).stream().filter(p -> p.symbol().equals(parkSymbol)).findFirst().orElse(null);
        Bar etfBar = parkSymbol == null ? null : bars.get(parkSymbol);
        Double funds = effectiveCash(portfolioId, day, s);
        if (funds == null) { notes.add("the broker's funds could not be read: nothing is bought today"); return new int[]{0, 0}; }
        double usable = funds, remaining = usable, need = 0;
        double etfUnit = etfBar == null || !etfBar.usable() ? 0 : etfBar.vwap() * (1 - ETF_SLIPPAGE);
        if (etf != null && etfUnit > 0) remaining += etf.qty() * etfUnit * 0.999 * prm.sameDayUsable();
        for (int i = 0; i < cands.size(); i++) {
            double b = Math.min(target, remaining * 0.999);
            if (b < minOrder) break;
            need += b;
            remaining -= b;
        }
        if (need > usable && etf != null && etfUnit > 0 && s.broker().hasOpenOrder(parkSymbol)) { notes.add(parkSymbol + " already has an open order at the broker: it is not sold again"); }
        else if (need > usable && etf != null && etfUnit > 0) {      // one ETF sale pays for every purchase the money can fund
            long units = Math.min(etf.qty(), (long) Math.ceil(((need - usable) / prm.sameDayUsable() + charges.etfSell(need) + 10) / (etfUnit * 0.999)));
            Placed order = parkingOrder(portfolioId, parkId, day, "SELL", units);
            var out = s.executor().run(s.broker(), new Broker.Request(order.ref(), parkId, parkSymbol, "SELL", units, null, etfBar.vwap(), true), s.quotes(), s.expired());
            tx.executeWithoutResult(t -> {
                lock(portfolioId);
                if (out.filled() > 0) {
                    recordFills(order.id(), portfolioId, "SELL", out, etfBar.vwap(), true, day, prm.sameDayUsable());
                    reducePosition(etf.positionId(), out.filled(), etf.qty(), order.id(), day);
                } else finishUnfilled(order.id(), out, false);
            });
            if (out.filled() > 0) etfOrders++; else notes.add("the parking ETF could not be sold (" + out.note() + "): purchases are limited to the cash at hand");
        }
        for (Cand c : cands) {
            if (s.expired().getAsBoolean()) { notes.add("the buy window ended: the remaining entries are not bought"); break; }
            Double now = effectiveCash(portfolioId, day, s);
            if (now == null) { notes.add("the broker's funds could not be read: no more purchases today"); break; }
            double cash = now;
            double budget = Math.min(target, cash * 0.999);
            long qty = (long) Math.floor(budget / (c.unit() * 1.0006));
            if (qty * c.unit() < minOrder) {
                if (budget < minOrder) { notes.add("not enough usable money for the next purchase (" + c.symbol() + "): no more purchases today"); break; }
                notes.add(c.symbol() + " costs " + round2(c.unit()) + " a share, too much for a position of " + round2(budget) + ": skipped, the next candidate is tried");
                continue;                                                      // one stock the budget cannot afford never blocks the cheaper ones behind it
            }
            if (s.broker().hasOpenOrder(c.symbol())) { notes.add(c.symbol() + " already has an open order at the broker: skipped"); continue; }
            String ref = "P" + portfolioId + ":" + day + ":" + c.symbol() + ":BUY";
            var order = jdbc.queryForList("INSERT INTO swing.sim_trade_order (portfolio_id, signal_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status) VALUES (?,?,?,'BUY','ENTRY',?,?,?,'PLANNED') ON CONFLICT (client_ref) DO NOTHING RETURNING order_id",
                    Long.class, portfolioId, c.signalId(), c.securityId(), Date.valueOf(day), qty, ref);
            if (order.isEmpty()) continue;
            long orderId = order.get(0);
            var out = s.executor().run(s.broker(), new Broker.Request(ref, c.securityId(), c.symbol(), "BUY", qty, null, c.bar().vwap(), false), s.quotes(), s.expired());
            boolean[] ok = {false};
            tx.executeWithoutResult(t -> {
                lock(portfolioId);
                if (out.filled() == 0) { finishUnfilled(orderId, out, false); return; }
                recordFills(orderId, portfolioId, "BUY", out, c.bar().vwap(), false, day, 1);
                double cost = Math.round(out.averagePrice() * 10000) / 10000.0;
                long positionId = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on, entry_signal_id) VALUES (?,?,'OPEN',?,?,?,?) RETURNING position_id", Long.class, portfolioId, c.securityId(), out.filled(), cost, Date.valueOf(day), c.signalId());
                jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after, execution_id) VALUES (?,?,'BUY',?,?,?,(SELECT max(execution_id) FROM swing.sim_trade_execution WHERE order_id = ?))", positionId, Date.valueOf(day), out.filled(), out.filled(), cost, orderId);
                jdbc.update("UPDATE swing.strategy_signal SET signal_status = 'EXECUTED' WHERE signal_id = ?", c.signalId());
                ok[0] = true;
            });
            if (ok[0]) bought++;
            if (out.filled() < qty) notes.add(c.symbol() + ": bought " + out.filled() + " of " + qty + (out.note() == null ? "" : " (" + out.note() + ")"));
        }
        return new int[]{bought, etfOrders};
    }

    /**
     * The cash an order may use right now: our own ledger, and when the broker reports its real funds the smaller of the two. Real money that cannot read the
     * broker's funds returns null (no order is sent on a guess). Read again before EVERY order, so no order is sized on a stale balance.
     */
    private Double effectiveCash(long portfolioId, LocalDate day, Session s) {
        double ledger = usableCash(portfolioId, day);
        var broker = s.broker().availableFunds();
        if (broker.isPresent()) return Math.min(ledger, broker.getAsDouble());
        return s.broker().requiresFunds() ? null : ledger;
    }

    private void skip(long signalId, String reason) {
        jdbc.update("UPDATE swing.strategy_signal SET signal_status = 'SKIPPED', status_reason = ? WHERE signal_id = ?", reason, signalId);
    }

    // ------------------------------------------------------------------ 3. parking

    /** Idle usable cash above the buffer goes into the liquid ETF, last of the day. Not done on a day the ETF was sold (the leftover waits for tomorrow). */
    private int park(long portfolioId, LocalDate day, Map<String, Bar> bars, Params prm, Long parkId, String parkSymbol, List<String> notes, Session s) {
        Bar bar = bars.get(parkSymbol);
        if (bar == null || !bar.usable()) { notes.add("no usable price for " + parkSymbol + ": idle cash not parked"); return 0; }
        if (jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order WHERE portfolio_id = ? AND planned_for_date = ? AND order_purpose = 'PARKING' AND side = 'SELL'", Integer.class, portfolioId, Date.valueOf(day)) > 0) return 0;
        Double funds = effectiveCash(portfolioId, day, s);
        if (funds == null) { notes.add("the broker's funds could not be read: idle cash not parked"); return 0; }
        if (s.broker().hasOpenOrder(parkSymbol)) { notes.add(parkSymbol + " already has an open order at the broker: idle cash not parked"); return 0; }
        double idle = funds - prm.parkBuffer() * equity(portfolioId, day, bars);
        double unit = bar.vwap() * (1 + Math.max(ETF_SLIPPAGE, s.executor().cap(true)));
        long units = (long) Math.floor((idle - charges.etfBuy(idle)) / (unit * 1.0006));
        if (idle < prm.parkMin() || units <= 0) return 0;
        Placed order = parkingOrder(portfolioId, parkId, day, "BUY", units);
        var out = s.executor().run(s.broker(), new Broker.Request(order.ref(), parkId, parkSymbol, "BUY", units, null, bar.vwap(), true), s.quotes(), s.expired());
        boolean[] ok = {false};
        tx.executeWithoutResult(t -> {
            lock(portfolioId);
            if (out.filled() == 0) { finishUnfilled(order.id(), out, false); return; }
            recordFills(order.id(), portfolioId, "BUY", out, bar.vwap(), true, day, 1);
            double price = out.averagePrice();
            var existing = jdbc.queryForList("SELECT position_id, quantity, average_cost::float8 AS avg FROM swing.sim_position WHERE portfolio_id = ? AND security_id = ? AND position_status = 'OPEN'", portfolioId, parkId);
            long positionId, total;
            if (existing.isEmpty()) {
                total = out.filled();
                positionId = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',?,?,?) RETURNING position_id", Long.class, portfolioId, parkId, out.filled(), Math.round(price * 10000) / 10000.0, Date.valueOf(day));
            } else {
                positionId = ((Number) existing.get(0).get("position_id")).longValue();
                long old = ((Number) existing.get(0).get("quantity")).longValue();
                total = old + out.filled();
                jdbc.update("UPDATE swing.sim_position SET quantity = ?, average_cost = ? WHERE position_id = ?", total, (old * ((Number) existing.get(0).get("avg")).doubleValue() + out.filled() * price) / total, positionId);
            }
            jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after, execution_id) SELECT ?, ?, 'BUY', ?, ?, average_cost, (SELECT max(execution_id) FROM swing.sim_trade_execution WHERE order_id = ?) FROM swing.sim_position WHERE position_id = ?",
                    positionId, Date.valueOf(day), out.filled(), total, order.id(), positionId);
            ok[0] = true;
        });
        if (!ok[0]) notes.add("the parking order for " + parkSymbol + " was not filled (" + out.note() + ")");
        return ok[0] ? 1 : 0;
    }

    private Placed parkingOrder(long portfolioId, long parkId, LocalDate day, String side, long qty) {
        int n = jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order WHERE portfolio_id = ? AND planned_for_date = ? AND order_purpose = 'PARKING'", Integer.class, portfolioId, Date.valueOf(day)) + 1;
        String ref = "P" + portfolioId + ":" + day + ":" + parkId + ":" + side + ":PARK:" + n;
        long id = jdbc.queryForObject("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status) VALUES (?,?,?,'PARKING',?,?,?,'PLANNED') RETURNING order_id",
                Long.class, portfolioId, parkId, side, Date.valueOf(day), qty, ref);
        return new Placed(id, ref);
    }

    // ------------------------------------------------------------------ fills, positions, valuation

    /**
     * Books what the broker reported for an order: one execution per fill with its price and quantity, the cash (a sale locks (1 - usableShare) of its credit until the next
     * day) and the charges (the DP charge once per sale), then the state of the order itself: FILLED, or PARTIAL with the quantity filled so far.
     * referencePrice is the price the plan was made with; the slippage recorded is the difference to the price actually obtained.
     */
    private void recordFills(long orderId, long portfolioId, String side, OrderExecutor.Outcome out, double referencePrice, boolean etf, LocalDate day, double usableShare) {
        boolean sell = side.equals("SELL");
        int index = 0;
        for (Broker.Fill f : out.fills()) {
            double price = round2(f.price());
            double gross = round2(f.quantity() * price);
            double fee = round2(sell ? (etf ? charges.etfSell(gross) : charges.sell(gross)) : (etf ? charges.etfBuy(gross) : charges.buy(gross)));
            if (sell && index > 0) fee = round2(Math.max(0, fee - charges.dpCharge()));
            double slipPct = referencePrice > 0 ? (sell ? 1 - price / referencePrice : price / referencePrice - 1) * 100 : 0;
            long exec = jdbc.queryForObject("INSERT INTO swing.sim_trade_execution (order_id, execution_date, quantity, reference_price, slippage_pct, fill_price, gross_value, charges_total, broker_trade_ref) VALUES (?,?,?,?,?,?,?,?,?) RETURNING execution_id",
                    Long.class, orderId, Date.valueOf(day), f.quantity(), referencePrice, Math.round(slipPct * 10000) / 10000.0, price, gross, fee, f.tradeRef());
            double locked = sell ? round2(gross * (1 - usableShare)) : 0;
            jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount, execution_id, locked_amount, locked_until) VALUES (?,?,?,?,?,?,?)", portfolioId, Date.valueOf(day), side, sell ? gross : -gross, exec, locked, locked > 0 ? Date.valueOf(day.plusDays(1)) : null);
            jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount, execution_id) VALUES (?,?,'CHARGES',?,?)", portfolioId, Date.valueOf(day), -fee, exec);
            index++;
        }
        jdbc.update("UPDATE swing.sim_trade_order SET order_status = ?, filled_quantity = ?, attempts = ?, limit_price = ?, reject_code = ?, broker_order_ref = ?, order_note = COALESCE(?, order_note), updated_at = now() WHERE order_id = ?",
                "FILLED".equals(out.status()) ? "FILLED" : "PARTIAL", out.filled(), out.attempts(), out.lastLimit(), out.rejectCode(), out.brokerRef(), out.note(), orderId);
    }

    /** An order nothing was filled for: REJECTED if the broker refused it, otherwise CANCELLED. The owner's manual sale is not given up: it stays PLANNED for the next day. */
    private void finishUnfilled(long orderId, OrderExecutor.Outcome out, boolean keepForTomorrow) {
        String status = keepForTomorrow ? "PLANNED" : "REJECTED".equals(out.status()) ? "REJECTED" : "CANCELLED";
        jdbc.update("UPDATE swing.sim_trade_order SET order_status = ?, attempts = ?, limit_price = ?, reject_code = ?, broker_order_ref = ?, order_note = COALESCE(?, order_note), updated_at = now() WHERE order_id = ?",
                status, out.attempts(), out.lastLimit(), out.rejectCode(), out.brokerRef(), out.note(), orderId);
    }

    private void reducePosition(long positionId, long qty, long held, long orderId, LocalDate day) {
        long left = held - qty;
        jdbc.update("UPDATE swing.sim_position SET quantity = ?, position_status = ?, closed_on = ? WHERE position_id = ?", left, left == 0 ? "CLOSED" : "OPEN", left == 0 ? Date.valueOf(day) : null, positionId);
        if (left == 0) jdbc.update("UPDATE swing.sim_trade_order SET order_status = 'CANCELLED', updated_at = now() WHERE order_status = 'PLANNED' AND side = 'SELL' AND (portfolio_id, security_id) = (SELECT portfolio_id, security_id FROM swing.sim_position WHERE position_id = ?)", positionId);
        jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after, execution_id) "
                + "SELECT ?, ?, ?, ?, ?, average_cost, (SELECT max(execution_id) FROM swing.sim_trade_execution WHERE order_id = ?) FROM swing.sim_position WHERE position_id = ?",
                positionId, Date.valueOf(day), left == 0 ? "SELL" : "PARTIAL_SELL", -qty, left, orderId, positionId);
    }

    private Double avgTurnover(long securityId) {
        var r = jdbc.queryForList("SELECT avg_turnover_60::float8 FROM swing.daily_stock_indicators WHERE security_id = ? AND avg_turnover_60 IS NOT NULL ORDER BY trade_date DESC LIMIT 1", Double.class, securityId);
        return r.isEmpty() ? null : r.get(0);
    }

    /** Account value as the research measured it: cash plus every open position at the previous close (adjusted to today's share basis). */
    public double equity(long portfolioId, LocalDate day, Map<String, Bar> bars) {
        double total = cash(portfolioId);
        for (Pos p : openPositions(portfolioId)) {
            Bar bar = bars.get(p.symbol());
            double px = bar != null && bar.prevClose() > 0 ? bar.prevClose() : lastClose(p.securityId(), day);
            total += p.qty() * px;
        }
        return total;
    }

    private double lastClose(long securityId, LocalDate day) {
        return jdbc.queryForList("SELECT close_price::float8 FROM swing.daily_stock_prices WHERE security_id = ? AND trade_date < ? ORDER BY trade_date DESC LIMIT 1", Double.class, securityId, Date.valueOf(day)).stream().findFirst().orElse(0.0);
    }

    /** The day's bars from the NSE file: raw open, high, low and close, the average traded price, and the previous ADJUSTED close. */
    private Map<String, Bar> nseBars(LocalDate day, Collection<String> symbols) {
        Map<String, Bar> out = new HashMap<>();
        jdbc.query("SELECT c.current_symbol, v.open_price::float8, v.high_price::float8, v.low_price::float8, v.close_price::float8, "
                + "CASE WHEN v.volume > 0 AND v.traded_value > 0 THEN (v.traded_value / v.volume)::float8 ELSE v.close_price::float8 END, "
                + "COALESCE((SELECT p.close_price FROM swing.daily_stock_prices p WHERE p.security_id = v.security_id AND p.trade_date < v.trade_date ORDER BY p.trade_date DESC LIMIT 1), 0)::float8 "
                + "FROM swing.v_security_raw_price v JOIN swing.symbol_config c USING (security_id) WHERE v.trade_date = ? AND c.current_symbol = ANY(?)",
                rs -> { out.put(rs.getString(1), new Bar(rs.getDouble(2), rs.getDouble(3), rs.getDouble(4), rs.getDouble(5), rs.getDouble(6), rs.getDouble(7))); },
                Date.valueOf(day), symbols.toArray(new String[0]));
        return out;
    }
}
