package com.trading.scanner.swing.ops;

import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.swing.data.CorporateActionService;
import com.trading.scanner.swing.portfolio.OrderEngine;
import com.trading.scanner.swing.portfolio.PositionAdjuster;
import com.trading.scanner.swing.ops.SwingController.Merger;
import com.trading.scanner.swing.ops.SwingController.Amount;
import com.trading.scanner.swing.ops.SwingController.CreatePortfolio;
import com.trading.scanner.swing.ops.SwingController.ManualExit;
import com.trading.scanner.swing.ops.SwingController.Resolution;
import com.trading.scanner.swing.ops.SwingController.RightsSale;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SwingControllerTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 30);
    private OrderEngine engine;
    private CorporateActionService actions;
    private PositionAdjuster positions;
    private SwingExecution execution;
    private SwingViewService view;
    private com.trading.scanner.swing.broker.QuoteSource quotes;
    private SwingController controller;

    @BeforeEach
    void setUp() {
        engine = mock(OrderEngine.class);
        actions = mock(CorporateActionService.class);
        positions = mock(PositionAdjuster.class);
        TimeProvider time = mock(TimeProvider.class);
        when(time.today()).thenReturn(TODAY);
        execution = mock(SwingExecution.class);
        view = mock(SwingViewService.class);
        quotes = mock(com.trading.scanner.swing.broker.QuoteSource.class);
        controller = new SwingController(engine, actions, positions, time, execution, view, quotes);
    }

    @Test
    void aPortfolioDefaultsToStrategyOneAndTheLiquidEtf() {
        when(engine.createPaperPortfolio("TREND_MOMENTUM", "Main", BigDecimal.valueOf(100000), "LIQUIDBEES", TODAY)).thenReturn(5L);
        var r = controller.createPortfolio(new CreatePortfolio("Main", BigDecimal.valueOf(100000), null, null));
        assertEquals(5L, r.get("portfolioId"));
        assertEquals(true, r.get("success"));
        controller.createPortfolio(new CreatePortfolio("Other", BigDecimal.TEN, "S2", "GOLDBEES"));
        verify(engine).createPaperPortfolio("S2", "Other", BigDecimal.TEN, "GOLDBEES", TODAY);
    }

    @Test
    void depositGoesToTheLedgerAndReturnsTheCash() {
        when(engine.cash(5)).thenReturn(150000.0);
        var r = controller.deposit(5, new Amount(BigDecimal.valueOf(50000), "salary"));
        verify(engine).deposit(5, BigDecimal.valueOf(50000), TODAY, "salary");
        assertEquals(150000.0, r.get("cash"));
    }

    @Test
    void aManualExitIsPlannedForTheNextExitStage() {
        when(engine.requestManualExit(5, "ABC", "news", TODAY)).thenReturn(77L);
        assertEquals(77L, controller.manualExit(5, new ManualExit("ABC", "news")).get("orderId"));
    }

    @Test
    void aHoldingIsLockedAndUnlockedAndTheCorporateActionsComeFromTheView() {
        assertEquals(true, controller.lockHolding(5, new SwingController.Lock(" abc ", true)).get("locked"));
        verify(engine).setAutoSellLock(5, "ABC", true);
        controller.lockHolding(5, new SwingController.Lock(null, false));
        verify(engine).setAutoSellLock(5, "", false);
        var months = java.util.List.<java.util.Map<String, Object>>of(java.util.Map.of("month", "November 2026"));
        when(view.corporateActions(TODAY)).thenReturn(months);
        assertEquals(months, controller.corporateActions());
    }

    @Test
    void aRightsSaleBooksTheProceeds() {
        controller.rightsSold(9, new RightsSale(BigDecimal.valueOf(1234.5)));
        verify(actions).confirmEntitlementSold(9, BigDecimal.valueOf(1234.5), TODAY);
    }

    @Test
    void theScreenReadsTheOverviewOrdersSignalsAndWorkflow() {
        when(view.portfolios(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(Map.of("id", 1)));
        when(view.reviews()).thenReturn(List.of());
        var o = controller.overview();
        assertEquals("2026-11-30", o.get("today"));
        assertEquals(1, ((List<?>) o.get("portfolios")).size());
        when(view.orders(1L, 14)).thenReturn(List.of(Map.of("order_id", 5)));
        assertEquals(1, controller.orders(1L, 14).size());
        when(view.signals(1L)).thenReturn(List.of());
        assertTrue(controller.signals(1L).isEmpty());
        when(view.workflow(7)).thenReturn(List.of(Map.of("step", "EXITS")));
        assertEquals("EXITS", controller.workflow(7).get(0).get("step"));
    }

    @Test
    void aQuoteForTheOrderFormShowsTheBestBidAndAskAndAMissingQuoteIsAClearError() {
        when(quotes.quotes(org.mockito.ArgumentMatchers.any())).thenReturn(Map.of("ABC", new com.trading.scanner.swing.broker.QuoteSource.Quote(100, 99, 101, 98, 99, List.of(new com.trading.scanner.swing.broker.QuoteSource.Level(99.9, 10)), List.of(), 110.0, 90.0)));
        var q = controller.quote(" abc ");
        assertEquals(100.0, q.get("ltp"));
        assertEquals(99.9, q.get("bestBid"));
        assertNull(q.get("bestAsk"));
        assertEquals(110.0, q.get("upperCircuit"));
        assertThrows(IllegalArgumentException.class, () -> controller.quote("NOPE"));
    }

    @Test
    void anOrderFromTheScreenIsPlacedThroughTheExecutionAndTheOutcomeIsReturned() {
        when(execution.manualOrder(3, "ABC", "BUY", 10, 101.5)).thenReturn(new OrderEngine.ManualResult(9, "PARTIAL", 6, 101.2, "the window ended"));
        var r = controller.placeOrder(3, new SwingController.Order("ABC", "BUY", 10, 101.5));
        assertEquals(true, r.get("success"));
        assertEquals("PARTIAL", r.get("status"));
        assertEquals(6L, r.get("filled"));
        when(execution.manualOrder(3, "ABC", "SELL", 5, null)).thenReturn(new OrderEngine.ManualResult(10, "CANCELLED", 0, 0, null));
        assertEquals(false, controller.placeOrder(3, new SwingController.Order("ABC", "SELL", 5, null)).get("success"));
    }

    @Test
    void theSwingPageIsServedOnTheSamePortUnderSwing() {
        assertEquals("forward:/swing/index.html", new SwingPageController().page());
    }

    @Test
    void anAcquiredCompanyIsConvertedAtTheSwapRatio() {
        when(positions.convertMerger(8, "BIGCO", 2.0, 5.0, "venky")).thenReturn(3);
        assertEquals(3, controller.merger(8, new Merger("BIGCO", 2, 5, "venky")).get("positionsConverted"));
    }

    @Test
    void aReviewIsAppliedWithAFactorOrRejectedWithout() {
        when(actions.resolve(3, 0.5, "venky", "checked")).thenReturn(Optional.of(new CorporateActionService.Applied(1, TODAY, 3, 0.5)));
        assertEquals(true, controller.resolve(3, new Resolution(0.5, "venky", "checked")).get("applied"));
        when(actions.resolve(4, null, "OWNER", "no effect")).thenReturn(Optional.empty());
        assertEquals(false, controller.resolve(4, new Resolution(null, null, "no effect")).get("applied"));
    }
}
