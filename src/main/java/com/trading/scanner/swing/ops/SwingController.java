package com.trading.scanner.swing.ops;

import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.swing.broker.QuoteSource;
import com.trading.scanner.swing.data.CorporateActionService;
import com.trading.scanner.swing.portfolio.OrderEngine;
import com.trading.scanner.swing.portfolio.PositionAdjuster;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The few owner actions the swing system needs, under /admin/** so the optional X-Admin-Token protection applies (errors come back as 400 or 409 through the shared exception handler):
 * create a paper portfolio, add money, sell a stock by hand, confirm the sale of a rights entitlement, decide a corporate action under review, convert positions of an acquired company.
 */
@RestController
@RequestMapping("/admin/swing")
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class SwingController {

    public record CreatePortfolio(String name, BigDecimal capital, String strategyCode, String parkingSymbol) {}
    public record Amount(BigDecimal amount, String note) {}
    public record ManualExit(String symbol, String reason) {}
    public record Lock(String symbol, boolean locked) {}
    public record RightsSale(BigDecimal proceeds) {}
    /** factor: the price factor to apply from the ex-date; leave it out (or 0) to reject the action. */
    public record Merger(String acquirerSymbol, double newShares, double oldShares, String by) {}
    /** limitPrice empty: a market order for a sale, the live price plus a small cap for a buy. */
    public record Order(String symbol, String side, long quantity, Double limitPrice) {}
    public record Resolution(Double factor, String by, String note) {}

    private final OrderEngine engine;
    private final CorporateActionService actions;
    private final PositionAdjuster positions;
    private final TimeProvider time;
    private final SwingExecution execution;
    private final SwingViewService view;
    private final QuoteSource quotes;

    public SwingController(OrderEngine engine, CorporateActionService actions, PositionAdjuster positions, TimeProvider time, SwingExecution execution, SwingViewService view, QuoteSource quotes) {
        this.engine = engine;
        this.actions = actions;
        this.positions = positions;
        this.time = time;
        this.execution = execution;
        this.view = view;
        this.quotes = quotes;
    }

    // ------------------------------------------------------------------ the screen (/swing)

    @GetMapping("/api/overview")
    public Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("today", time.today().toString());
        m.put("portfolios", view.portfolios(time.today()));
        m.put("reviews", view.reviews());
        return m;
    }

    @GetMapping("/api/orders")
    public List<Map<String, Object>> orders(@RequestParam(required = false) Long portfolioId, @RequestParam(defaultValue = "14") int days) {
        return view.orders(portfolioId, days);
    }

    @GetMapping("/api/signals")
    public List<Map<String, Object>> signals(@RequestParam long portfolioId) {
        return view.signals(portfolioId);
    }

    /** This month's remaining corporate actions and, in the last 10 days of a month, next month's. */
    @GetMapping("/api/corporate-actions")
    public List<Map<String, Object>> corporateActions() {
        return view.corporateActions(time.today());
    }

    @GetMapping("/api/workflow")
    public List<Map<String, Object>> workflow(@RequestParam(defaultValue = "7") int days) {
        return view.workflow(days);
    }

    /** The live price and the best bid and ask of a stock, for the order form. */
    @GetMapping("/api/quote")
    public Map<String, Object> quote(@RequestParam String symbol) {
        String s = symbol.trim().toUpperCase(java.util.Locale.ROOT);
        var q = quotes.quotes(List.of(s)).get(s);
        if (q == null) throw new IllegalArgumentException("no live quote for " + s + " right now");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("symbol", s);
        m.put("ltp", q.ltp());
        m.put("open", q.open());
        m.put("high", q.high());
        m.put("low", q.low());
        m.put("previousClose", q.previousClose());
        m.put("bestBid", q.bids().isEmpty() ? null : q.bids().get(0).price());
        m.put("bestAsk", q.asks().isEmpty() ? null : q.asks().get(0).price());
        m.put("upperCircuit", q.upperCircuit());
        m.put("lowerCircuit", q.lowerCircuit());
        return m;
    }

    /** Buy or sell by hand: goes through the portfolio's broker at once (the API, so without the broker's manual-order commission). */
    @PostMapping("/portfolios/{id}/orders")
    public Map<String, Object> placeOrder(@PathVariable long id, @RequestBody Order o) {
        var r = execution.manualOrder(id, o.symbol(), o.side(), o.quantity(), o.limitPrice());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", r.filled() > 0);
        m.put("orderId", r.orderId());
        m.put("status", r.status());
        m.put("filled", r.filled());
        m.put("averagePrice", r.averagePrice());
        m.put("note", r.note());
        return m;
    }

    @PostMapping("/portfolios")
    public Map<String, Object> createPortfolio(@RequestBody CreatePortfolio r) {
        long id = engine.createPaperPortfolio(r.strategyCode() == null ? "TREND_MOMENTUM" : r.strategyCode(), r.name(), r.capital(), r.parkingSymbol() == null ? "LIQUIDBEES" : r.parkingSymbol(), time.today());
        return Map.of("success", true, "portfolioId", id);
    }

    /** New money is used by the next trading day's run; nothing is bought in the middle of the day. */
    @PostMapping("/portfolios/{id}/deposit")
    public Map<String, Object> deposit(@PathVariable long id, @RequestBody Amount a) {
        engine.deposit(id, a.amount(), time.today(), a.note());
        return Map.of("success", true, "cash", engine.cash(id));
    }

    /** Plans a full sale at the next 09:17 exit stage and blocks buying the stock back for the configured days. */
    @PostMapping("/portfolios/{id}/manual-exit")
    public Map<String, Object> manualExit(@PathVariable long id, @RequestBody ManualExit r) {
        return Map.of("success", true, "orderId", engine.requestManualExit(id, r.symbol(), r.reason(), time.today()));
    }

    /** Locks (or unlocks) a holding: while locked the strategy sells nothing of it, only the owner's own orders do. */
    @PostMapping("/portfolios/{id}/lock")
    public Map<String, Object> lockHolding(@PathVariable long id, @RequestBody Lock r) {
        engine.setAutoSellLock(id, r.symbol() == null ? "" : r.symbol().trim().toUpperCase(java.util.Locale.ROOT), r.locked());
        return Map.of("success", true, "locked", r.locked());
    }

    @PostMapping("/rights/{entitlementId}/sold")
    public Map<String, Object> rightsSold(@PathVariable long entitlementId, @RequestBody RightsSale r) {
        actions.confirmEntitlementSold(entitlementId, r.proceeds(), time.today());
        return Map.of("success", true);
    }

    /** The decision takes effect in the next nightly run (prices rebuilt, positions adjusted). */
    @PostMapping("/corporate-actions/{id}/resolve")
    public Map<String, Object> resolve(@PathVariable long id, @RequestBody Resolution r) {
        var applied = actions.resolve(id, r.factor(), r.by() == null ? "OWNER" : r.by(), r.note());
        return Map.of("success", true, "applied", applied.isPresent());
    }

    /** A held company was acquired: its positions become positions in the acquirer at the swap ratio (newShares of the acquirer for every oldShares held). */
    @PostMapping("/corporate-actions/{id}/merger")
    public Map<String, Object> merger(@PathVariable long id, @RequestBody Merger r) {
        return Map.of("success", true, "positionsConverted", positions.convertMerger(id, r.acquirerSymbol(), r.newShares(), r.oldShares(), r.by()));
    }
}
