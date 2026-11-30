package com.trading.scanner.strategy.research;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.execution.LiveStrategyExecutionConductor;
import com.trading.scanner.model.MarketCandle;
import com.trading.scanner.risk.BrokerChargesCalculator;
import com.trading.scanner.risk.model.PortfolioMode;
import com.trading.scanner.strategy.StrategyPositionHandler;
import com.trading.scanner.strategy.cache.StockContextCache;
import com.trading.scanner.strategy.engine.MasterMarketFilterService;
import com.trading.scanner.strategy.fchb.FchbPositionHandler;
import com.trading.scanner.strategy.fchb.FchbStrategy;
import com.trading.scanner.strategy.model.MarketState;
import com.trading.scanner.strategy.model.PositionAction;
import com.trading.scanner.strategy.model.PositionSnapshot;
import com.trading.scanner.strategy.model.StockContext;
import com.trading.scanner.strategy.model.StrategyEvaluation;
import com.trading.scanner.strategy.replay.DailyReplayReport;
import com.trading.scanner.strategy.replay.DatabaseMarketReplayLoader;
import com.trading.scanner.strategy.replay.HistoricalMarketDay;
import com.trading.scanner.strategy.replay.ReplayTrade;
import com.trading.scanner.strategy.replay.StrategyPerformanceReplayRunner;
import com.trading.scanner.strategy.replay.TestReplayExecutionContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;

/**
 * Local research harness (never committed). Replays stored sessions through the production conductor and
 * exports trades, the gate funnel and per-day facts to CSV for offline analysis.
 *
 * Properties: -Dscenario=BASE -Dstart=2026-06-15 -Dend=2026-11-20 -Dout=<dir> [-DmaxDays=N] [-DuniverseSize=500]
 *
 * Scenarios only vary the harness around production classes (tick order, exit/entry filters wrapped around the
 * production handler/strategy, conductor variants). No production code is changed.
 */
@Tag("replay")
class ReplayResearchTest {

    private static final LocalTime WIND_DOWN = LocalTime.of(14, 45);
    private static final LocalTime HARD_CLOSE = LocalTime.of(14, 55);

    /** Wraps the production handler and suppresses selected exit reasons (what-if, never used live). */
    private static final class FilteringHandler implements StrategyPositionHandler {
        private final FchbPositionHandler delegate = new FchbPositionHandler();
        private final Set<String> suppressed;

        FilteringHandler(Set<String> suppressed) {
            this.suppressed = suppressed;
        }

        @Override
        public int getStrategyId() {
            return delegate.getStrategyId();
        }

        @Override
        public String getStrategyKey() {
            return delegate.getStrategyKey();
        }

        @Override
        public PositionAction evaluatePosition(PositionSnapshot position, Double ltp, MarketCandle last1m,
                                               Double atr, LocalTime time, Map<String, String> params) {
            PositionAction action = delegate.evaluatePosition(position, ltp, last1m, atr, time, params);
            if (action != null && action.type() == PositionAction.ActionType.FULL_EXIT
                    && action.reason() != null && suppressed.contains(action.reason())) {
                return PositionAction.hold();
            }
            return action;
        }
    }

    /** Production strategy plus an extra what-if filter applied to its qualified proposals. */
    private static final class FilteredStrategy extends FchbStrategy {
        private final LocalTime lastCandleStart;
        private final double minVolX;
        private final boolean greenOnly;
        private final Double sectorMin;
        private final boolean sectorBeatsNifty;

        FilteredStrategy(LocalTime lastCandleStart, double minVolX, boolean greenOnly,
                         Double sectorMin, boolean sectorBeatsNifty) {
            this.lastCandleStart = lastCandleStart;
            this.minVolX = minVolX;
            this.greenOnly = greenOnly;
            this.sectorMin = sectorMin;
            this.sectorBeatsNifty = sectorBeatsNifty;
        }

        @Override
        public StrategyEvaluation evaluate(StockContext context, MarketState marketState, Map<String, String> parameters) {
            StrategyEvaluation eval = super.evaluate(context, marketState, parameters);
            if (!eval.isQualified() || context == null) {
                return eval;
            }
            MarketCandle c5 = context.latest5mCandle();
            if (lastCandleStart != null && c5 != null && c5.getCandleTime().toLocalTime().isAfter(lastCandleStart)) {
                return StrategyEvaluation.notQualified(0.0, eval.passedConditions(), List.of("RESEARCH_ENTRY_WINDOW"), "RESEARCH_LATE");
            }
            if (minVolX > 0 && (context.volX() == null || context.volX() < minVolX)) {
                return StrategyEvaluation.notQualified(0.0, eval.passedConditions(), List.of("RESEARCH_MIN_VOLX"), "RESEARCH_VOLX");
            }
            if (greenOnly && eval.proposal() != null
                    && Number.class.isInstance(eval.proposal().ruleContext().get("yellowCount"))
                    && ((Number) eval.proposal().ruleContext().get("yellowCount")).intValue() > 0) {
                return StrategyEvaluation.notQualified(0.0, eval.passedConditions(), List.of("RESEARCH_GREEN_ONLY"), "RESEARCH_YELLOW");
            }
            if (sectorMin != null || sectorBeatsNifty) {
                Double sector = context.sectorVwapDistancePercent();
                Double nifty = context.niftyVwapDistancePercent();
                // fail closed: a stock with no mapped sector index data cannot pass a sector filter
                if (sector == null) {
                    return StrategyEvaluation.notQualified(0.0, eval.passedConditions(), List.of("RESEARCH_SECTOR_MISSING"), "RESEARCH_SECTOR");
                }
                if (sectorMin != null && sector < sectorMin) {
                    return StrategyEvaluation.notQualified(0.0, eval.passedConditions(), List.of("RESEARCH_SECTOR_WEAK"), "RESEARCH_SECTOR");
                }
                if (sectorBeatsNifty && (nifty == null || sector < nifty)) {
                    return StrategyEvaluation.notQualified(0.0, eval.passedConditions(), List.of("RESEARCH_SECTOR_BELOW_NIFTY"), "RESEARCH_SECTOR");
                }
            }
            return eval;
        }
    }

    private record Scenario(String name, StrategyPerformanceReplayRunner.IntrabarOrder order,
                            Set<String> suppressedExits, LocalTime lastCandleStart, double minVolX,
                            boolean greenOnly, boolean conditionalWindDown, int maxConcurrent,
                            Double sectorMin, boolean sectorBeatsNifty) {
    }

    private static Scenario scenario(String name) {
        var adverse = StrategyPerformanceReplayRunner.IntrabarOrder.ADVERSE_FIRST;
        var favorable = StrategyPerformanceReplayRunner.IntrabarOrder.FAVORABLE_FIRST;
        Set<String> none = Set.of();
        return switch (name) {
            case "BASE" -> new Scenario(name, adverse, none, null, 0, false, false, 0, null, false);
            case "FAV_FIRST" -> new Scenario(name, favorable, none, null, 0, false, false, 0, null, false);
            case "NO_5A" -> new Scenario(name, adverse, Set.of("FAILED_BREAKOUT_EXIT"), null, 0, false, false, 0, null, false);
            case "NO_5A_5B" -> new Scenario(name, adverse, Set.of("FAILED_BREAKOUT_EXIT", "VWAP_BREAKDOWN_EXIT"), null, 0, false, false, 0, null, false);
            case "COND_WINDDOWN" -> new Scenario(name, adverse, none, null, 0, false, true, 0, null, false);
            case "ENTRY_END_1000" -> new Scenario(name, adverse, none, LocalTime.of(10, 0), 0, false, false, 0, null, false);
            case "ENTRY_END_0945" -> new Scenario(name, adverse, none, LocalTime.of(9, 45), 0, false, false, 0, null, false);
            case "MIN_VOLX_2_5" -> new Scenario(name, adverse, none, null, 2.5, false, false, 0, null, false);
            case "MIN_VOLX_3_5" -> new Scenario(name, adverse, none, null, 3.5, false, false, 0, null, false);
            case "GREEN_ONLY" -> new Scenario(name, adverse, none, null, 0, true, false, 0, null, false);
            case "MAX_2_OPEN" -> new Scenario(name, adverse, none, null, 0, false, false, 2, null, false);
            case "MAX_1_OPEN" -> new Scenario(name, adverse, none, null, 0, false, false, 1, null, false);
            case "SECTOR_POS" -> new Scenario(name, adverse, none, null, 0, false, false, 0, 0.0, false);
            case "SECTOR_0_15" -> new Scenario(name, adverse, none, null, 0, false, false, 0, 0.15, false);
            case "SECTOR_BEATS_NIFTY" -> new Scenario(name, adverse, none, null, 0, false, false, 0, null, true);
            case "SECTOR_POS_AND_BEATS" -> new Scenario(name, adverse, none, null, 0, false, false, 0, 0.0, true);
            default -> throw new IllegalArgumentException("unknown scenario " + name);
        };
    }

    private static StrategyPerformanceReplayRunner runnerFor(Scenario sc) {
        return new StrategyPerformanceReplayRunner(50000.0, sc.order()) {
            @Override
            protected LiveStrategyExecutionConductor createConductor(StockContextCache cache, FchbStrategy fchb,
                                                                     MasterMarketFilterService marketFilter,
                                                                     TestReplayExecutionContext exec,
                                                                     TimeProvider clock, TradingCalendar calendar) {
                if (!sc.conditionalWindDown() && sc.maxConcurrent() == 0) {
                    return super.createConductor(cache, fchb, marketFilter, exec, clock, calendar);
                }
                var positions = exec.getPositionManagerService();
                return new LiveStrategyExecutionConductor(cache, fchb, marketFilter, exec.getOrderExecutionService(),
                        positions, exec.getOrderAdapter(), exec.getLockManager(), clock, calendar) {
                    @Override
                    public void evaluateFiveMinuteSetup(String symbol, String exchange, MarketCandle candle5m) {
                        if (sc.maxConcurrent() > 0
                                && positions.getActivePositions(PortfolioMode.PAPER).size() >= sc.maxConcurrent()) {
                            return;
                        }
                        super.evaluateFiveMinuteSetup(symbol, exchange, candle5m);
                    }

                    @Override
                    public void evaluateOneMinutePosition(String symbol, String exchange, MarketCandle candle1m) {
                        LocalTime t = candle1m.getCandleTime().toLocalTime();
                        PositionSnapshot pos = positions.getPosition(PortfolioMode.PAPER, symbol);
                        if (sc.conditionalWindDown() && pos != null && !t.isBefore(WIND_DOWN) && t.isBefore(HARD_CLOSE)) {
                            boolean protectedAtBreakeven = pos.currentStopLoss() != null
                                    && pos.currentStopLoss() >= pos.entryPrice() - 0.05;
                            if (protectedAtBreakeven) {
                                // spec behaviour: a profit-protected runner is held to the 14:55 sweep
                                PositionAction a = positions.processMinuteCandleClose(
                                        PortfolioMode.PAPER, symbol, candle1m, null, t);
                                if (a != null && a.type() == PositionAction.ActionType.FULL_EXIT
                                        && a.reason() != null && !a.reason().contains("WIND_DOWN")) {
                                    exec.executeTacticalExit(symbol,
                                            candle1m.getClosePrice(), a.reason());
                                }
                                return;
                            }
                        }
                        super.evaluateOneMinutePosition(symbol, exchange, candle1m);
                    }
                };
            }
        };
    }

    @Test
    void run() throws IOException {
        String scName = System.getProperty("scenario", "BASE");
        LocalDate start = LocalDate.parse(System.getProperty("start", "2000-01-01"));
        LocalDate end = LocalDate.parse(System.getProperty("end", "2100-01-01"));
        int maxDays = Integer.parseInt(System.getProperty("maxDays", "0"));
        int universe = Integer.parseInt(System.getProperty("universeSize", "500"));
        Path out = Paths.get(System.getProperty("out", "research-out"));
        Files.createDirectories(out);
        Scenario sc = scenario(scName);
        BrokerChargesCalculator.setActiveBroker(BrokerChargesCalculator.BrokerModel.KOTAK_NEO);

        Path tradesCsv = out.resolve("trades_" + scName + ".csv");
        Path funnelCsv = out.resolve("funnel_" + scName + ".csv");
        Path daysCsv = out.resolve("days_" + scName + ".csv");
        for (Path p : List.of(tradesCsv, funnelCsv, daysCsv)) {
            Files.deleteIfExists(p);
        }
        append(tradesCsv, "scenario,date,symbol,entryTime,entryPrice,qty,stop,riskPerShare,t1Price,t1Hit,exitTime,exitPrice,"
                + "exitReason,gross,charges,net,peak,trough,volX,extensionPct,yellowCount,firstCandleHigh,firstCandleLow,"
                + "niftyDistPct,sectorDistPct,sectorIndex\n");
        append(funnelCsv, "scenario,date,reason,count\n");
        append(daysCsv, "scenario,date,baselineSymbols,symbolsWithCandles,decisions,qualified,trades,net,niftyDistAt0935\n");

        try (DatabaseMarketReplayLoader loader = new DatabaseMarketReplayLoader()) {
            List<LocalDate> dates = new ArrayList<>(loader.getAvailableTradingDates(null, null));
            dates.removeIf(d -> d.isBefore(start) || d.isAfter(end));
            if (maxDays > 0 && dates.size() > maxDays) {
                dates = new ArrayList<>(dates.subList(0, maxDays));
            }
            List<String> symbols = new ArrayList<>(loader.getTopStockUniverse(universe));
            Map<String, String> sectorIndexBySymbol = loader.loadSectorMappings();
            LocalDate rebuildBefore = LocalDate.parse(System.getProperty("rebuildContextsBefore", "2000-01-01"));
            ContextRebuilder rebuilder = null;
            if (dates.stream().anyMatch(d -> d.isBefore(rebuildBefore))) {
                Map<String, List<com.trading.scanner.model.StockPrice>> prices = loader.loadStockPrices();
                List<LocalDate> priceDates = new ArrayList<>();
                prices.getOrDefault("NIFTY", List.of()).forEach(p -> priceDates.add(p.getDate()));
                rebuilder = new ContextRebuilder(prices, priceDates);
            }
            final List<String> stockSymbols = new ArrayList<>(symbols);
            Set<String> sectorIndices = new TreeSet<>(sectorIndexBySymbol.values());
            symbols.addAll(sectorIndices); // sector index candles feed the production sector context
            System.out.println("RESEARCH scenario=" + scName + " sessions=" + dates.size() + " symbols=" + symbols.size());

            for (LocalDate date : dates) {
                HistoricalMarketDay day = loader.loadSingleMarketDay(date, symbols);
                if (day == null) {
                    continue;
                }
                if (rebuilder != null && date.isBefore(rebuildBefore)) {
                    day.setDailyContexts(rebuilder.rebuild(day, stockSymbols));
                }
                int baselineSymbols = 0;
                for (String sym : day.getDailyContexts().keySet()) {
                    Long b = day.getVolumeBaseline(sym, 20);
                    if (b != null && b > 0) {
                        baselineSymbols++;
                    }
                }
                Set<String> withCandles = new HashSet<>();
                day.getCandles1m().forEach(c -> withCandles.add(c.getSymbol()));

                Map<String, Integer> funnel = new TreeMap<>();
                Map<String, StrategyEvaluation> qualifiedAt = new HashMap<>();
                Map<String, Double> niftyDistAt = new HashMap<>();
                Map<String, Double> sectorDistAt = new HashMap<>();
                int[] decisions = {0, 0};
                double[] niftyAt0935 = {Double.NaN};

                FchbStrategy strategy = new FilteredStrategy(sc.lastCandleStart(), sc.minVolX(), sc.greenOnly(), sc.sectorMin(), sc.sectorBeatsNifty());
                StrategyPositionHandler handler = sc.suppressedExits().isEmpty()
                        ? new FchbPositionHandler() : new FilteringHandler(sc.suppressedExits());
                StrategyPerformanceReplayRunner runner = runnerFor(sc);
                runner.setSectorIndexBySymbol(sectorIndexBySymbol);
                runner.setDecisionObserver(d -> {
                    LocalTime t = d.decisionTime().toLocalTime();
                    if (t.isBefore(LocalTime.of(9, 35)) || t.isAfter(LocalTime.of(10, 20))) {
                        return;
                    }
                    decisions[0]++;
                    StrategyEvaluation ev = d.evaluation();
                    if (ev.isQualified()) {
                        decisions[1]++;
                        qualifiedAt.put(d.symbol() + "@" + d.decisionTime(), ev);
                        if (d.marketState() != null && d.marketState().vwapDistancePct() != null) {
                            niftyDistAt.put(d.symbol() + "@" + d.decisionTime(), d.marketState().vwapDistancePct());
                        }
                        if (d.context().sectorVwapDistancePercent() != null) {
                            sectorDistAt.put(d.symbol() + "@" + d.decisionTime(), d.context().sectorVwapDistancePercent());
                        }
                        funnel.merge("QUALIFIED", 1, Integer::sum);
                    } else {
                        for (String f : ev.failedConditions()) {
                            funnel.merge(f, 1, Integer::sum);
                        }
                        if (ev.failedConditions().isEmpty() && ev.failureReason() != null) {
                            funnel.merge("REASON_" + ev.failureReason(), 1, Integer::sum);
                        }
                    }
                    if (t.equals(LocalTime.of(9, 35)) && Double.isNaN(niftyAt0935[0])
                            && d.marketState() != null && d.marketState().vwapDistancePct() != null) {
                        niftyAt0935[0] = d.marketState().vwapDistancePct();
                    }
                });

                DailyReplayReport report = runner.replayDay(strategy, handler, day, 50000.0);

                StringBuilder tb = new StringBuilder();
                for (ReplayTrade t : report.getTrades()) {
                    String key = t.getSymbol() + "@" + t.getEntryTime();
                    StrategyEvaluation ev = qualifiedAt.get(key);
                    Map<String, Object> ctx = ev != null && ev.proposal() != null ? ev.proposal().ruleContext() : Map.of();
                    double risk = t.getEntryPrice() - t.getInitialStopLoss();
                    tb.append(sc.name()).append(',').append(date).append(',').append(t.getSymbol()).append(',')
                            .append(t.getEntryTime()).append(',').append(t.getEntryPrice()).append(',').append(t.getQuantity())
                            .append(',').append(t.getInitialStopLoss()).append(',').append(risk).append(',')
                            .append(t.getTarget1Price()).append(',').append(t.isTarget1Hit()).append(',')
                            .append(t.getFinalExitTime()).append(',').append(t.getFinalExitPrice()).append(',')
                            .append(t.getExitReason()).append(',').append(t.getGrossPnl()).append(',').append(t.getCharges())
                            .append(',').append(t.getNetPnl()).append(',').append(t.getPeakPrice()).append(',')
                            .append(t.getTroughPrice()).append(',').append(ctx.getOrDefault("volX", "")).append(',')
                            .append(ctx.getOrDefault("extensionPct", "")).append(',').append(ctx.getOrDefault("yellowCount", ""))
                            .append(',').append(ctx.getOrDefault("firstCandleHigh", "")).append(',')
                            .append(ctx.getOrDefault("firstCandleLow", "")).append(',')
                            .append(niftyDistAt.getOrDefault(key, Double.NaN)).append(',')
                            .append(sectorDistAt.getOrDefault(key, Double.NaN)).append(',')
                            .append(sectorIndexBySymbol.getOrDefault(t.getSymbol(), "")).append('\n');
                }
                append(tradesCsv, tb.toString());

                StringBuilder fb = new StringBuilder();
                funnel.forEach((k, v) -> fb.append(sc.name()).append(',').append(date).append(',').append(k).append(',')
                        .append(v).append('\n'));
                append(funnelCsv, fb.toString());
                append(daysCsv, sc.name() + "," + date + "," + baselineSymbols + "," + withCandles.size() + ","
                        + decisions[0] + "," + decisions[1] + "," + report.getExecutedTrades() + "," + report.getNetPnl()
                        + "," + niftyAt0935[0] + "\n");
                System.out.println("RESEARCH " + scName + " " + date + " base=" + baselineSymbols + " trades="
                        + report.getExecutedTrades() + " net=" + String.format("%.2f", report.getNetPnl()));
            }
        }
    }

    private static void append(Path file, String text) throws IOException {
        if (text.isEmpty()) {
            return;
        }
        try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND)) {
            w.write(text);
        }
    }
}
