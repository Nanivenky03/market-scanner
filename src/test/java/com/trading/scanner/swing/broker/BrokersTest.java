package com.trading.scanner.swing.broker;

import com.trading.scanner.service.provider.angelone.dto.AngelOneMarketDtos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BrokersTest {

    private static QuoteSource.Level lv(double p, long q) { return new QuoteSource.Level(p, q); }

    private static QuoteSource source(QuoteSource.Quote q) {
        return new QuoteSource() {
            @Override public Map<String, Quote> quotes(Collection<String> symbols) { return q == null ? Map.of() : Map.of("ABC", q); }
        };
    }

    private static Broker.Request buy(long qty, Double limit) { return new Broker.Request("R", 1, "ABC", "BUY", qty, limit, 100, false); }
    private static Broker.Request sell(long qty) { return new Broker.Request("R", 1, "ABC", "SELL", qty, null, 100, false); }

    private static QuoteSource.Quote book(List<QuoteSource.Level> bids, List<QuoteSource.Level> asks) {
        return new QuoteSource.Quote(100, 99, 101, 98, 99, bids, asks, null, null);
    }

    // ---------------------------------------------------------------- paper broker

    @Test
    void aBuyWalksTheAsksUpToItsLimitAndFillsInPartWhenTheBookIsThin() {
        var paper = new PaperBroker(source(book(List.of(), List.of(lv(100.0, 4), lv(100.5, 3), lv(102.0, 50)))), (id, etf) -> 0.005);
        var r = paper.place(buy(10, 101.0));
        assertFalse(r.rejected());
        assertEquals(7, r.filled(), "4 at 100.0 and 3 at 100.5; the next level is above the limit");
        assertEquals(List.of(4L, 3L), r.fills().stream().map(Broker.Fill::quantity).toList());
        assertEquals(100.5, r.fills().get(1).price());
    }

    @Test
    void aSaleWalksTheBidsDownAndAUnsortedBookIsHandled() {
        var paper = new PaperBroker(source(book(List.of(lv(99.0, 5), lv(99.5, 5)), List.of())), (id, etf) -> 0.005);
        var r = paper.place(sell(8));
        assertEquals(8, r.filled());
        assertEquals(99.5, r.fills().get(0).price(), "the best bid first");
        assertEquals(99.0, r.fills().get(1).price());
    }

    @Test
    void withoutDepthTheLastPriceWithSlippageIsUsedAndALimitStillApplies() {
        var paper = new PaperBroker(source(book(List.of(), List.of())), (id, etf) -> 0.005);
        var r = paper.place(buy(10, 101.0));
        assertEquals(10, r.filled());
        assertEquals(100.5, r.fills().get(0).price(), 1e-9);
        assertEquals(0, paper.place(buy(10, 100.2)).filled(), "100.5 is above the limit");
        assertEquals(99.5, paper.place(sell(3)).fills().get(0).price(), 1e-9);
    }

    @Test
    void aStockAtItsCircuitGivesNothingAndAMissingQuoteIsARefusalTheExecutorRetries() {
        var up = new QuoteSource.Quote(110, 100, 110, 100, 100, List.of(), List.of(lv(110, 100)), 110.0, 90.0);
        assertEquals(0, new PaperBroker(source(up), (id, etf) -> 0).place(buy(5, null)).filled(), "locked up: nobody sells");
        var down = new QuoteSource.Quote(90, 100, 100, 90, 100, List.of(lv(90, 100)), List.of(), 110.0, 90.0);
        assertEquals(0, new PaperBroker(source(down), (id, etf) -> 0).place(sell(5)).filled(), "locked down: nobody buys");
        var none = new PaperBroker(source(null), (id, etf) -> 0).place(buy(5, null));
        assertTrue(none.rejected());
        assertEquals(RejectPolicy.Kind.TRANSIENT, RejectPolicy.classify(none.rejectCode(), none.rejectMessage()));
    }

    // ---------------------------------------------------------------- historical broker

    @Test
    void theHistoricalBrokerFillsEverythingAtOnceWithTheModelledSlippage() {
        var h = new HistoricalBroker((id, etf) -> etf ? 0.0003 : 0.005);
        assertEquals(100.5, h.place(buy(10, null)).fills().get(0).price(), 1e-9);
        assertEquals(99.5, h.place(sell(10)).fills().get(0).price(), 1e-9);
        assertEquals(10, h.place(buy(10, null)).filled());
    }

    // ---------------------------------------------------------------- kotak broker

    /** A Kotak order book that answers from a script. */
    static final class FakeKotak implements KotakBroker.KotakApi {
        final List<String> calls = new ArrayList<>();
        final List<KotakBroker.OrderStatus> statuses = new ArrayList<>();
        boolean failPlace, failStatus, failFunds;
        double cash = 100000;
        java.util.Set<String> open = new java.util.HashSet<>();
        long held = 100;
        @Override public long holdingQuantity(String symbol) { if (failFunds) throw new KotakBroker.KotakApiException("holdings unavailable"); return held; }
        @Override public double availableCash() { if (failFunds) throw new KotakBroker.KotakApiException("limits unavailable"); return cash; }
        @Override public java.util.Set<String> openOrderSymbols() { if (failFunds) throw new KotakBroker.KotakApiException("orders unavailable"); return open; }
        @Override public String place(String symbol, String side, long quantity, Double limitPrice) {
            calls.add("place " + side + " " + quantity + " " + limitPrice);
            if (failPlace) throw new KotakBroker.KotakApiException("session expired");
            return "K1";
        }
        @Override public KotakBroker.OrderStatus status(String orderNumber) {
            calls.add("status");
            if (failStatus) throw new KotakBroker.KotakApiException("timeout");
            return statuses.size() > 1 ? statuses.remove(0) : statuses.get(0);
        }
        @Override public void cancel(String orderNumber) { calls.add("cancel"); }
    }

    private static KotakBroker.OrderStatus st(String state, long q, double avg) { return new KotakBroker.OrderStatus(state, q, avg, null, null, "T9"); }

    @Test
    void aCompletedKotakOrderReturnsTheQuantityAndTheAveragePriceTheBrokerReports() {
        var api = new FakeKotak();
        api.statuses.add(st("COMPLETE", 10, 100.37));
        var r = new KotakBroker(api, 1000, 100, ms -> { }).place(buy(10, 101.0));
        assertEquals(10, r.filled());
        assertEquals(100.37, r.fills().get(0).price());
        assertEquals("T9", r.fills().get(0).tradeRef());
        assertEquals("K1", r.brokerOrderRef());
        assertEquals(List.of("place BUY 10 101.0", "status"), api.calls);
    }

    @Test
    void anOrderStillOpenIsPolledThenCancelledAtTheEndOfTheWaitAndThePartFilledIsReturned() {
        var api = new FakeKotak();
        api.statuses.add(st("OPEN", 0, 0));
        api.statuses.add(st("OPEN", 3, 100.0));
        api.statuses.add(st("OPEN", 3, 100.0));
        api.statuses.add(st("CANCELLED", 3, 100.0));
        List<Long> pauses = new ArrayList<>();
        var r = new KotakBroker(api, 200, 100, pauses::add).place(buy(10, null));
        assertEquals(3, r.filled());
        assertEquals(2, pauses.size());
        assertTrue(api.calls.contains("cancel"));
    }

    @Test
    void aRejectedOrderCarriesTheBrokersCodeAndReason() {
        var api = new FakeKotak();
        api.statuses.add(new KotakBroker.OrderStatus("REJECTED", 0, 0, "RMS:123", "Insufficient funds", null));
        var r = new KotakBroker(api, 1000, 100, ms -> { }).place(buy(10, null));
        assertTrue(r.rejected());
        assertEquals("RMS:123", r.rejectCode());
        assertEquals(RejectPolicy.Kind.FUNDS, RejectPolicy.classify(r.rejectCode(), r.rejectMessage()));
    }

    @Test
    void aFailureToPlaceIsATransientRefusalAndAFailureToReadTheStateIsNeverRetried() {
        var api = new FakeKotak();
        api.failPlace = true;
        var r = new KotakBroker(api, 1000, 100, ms -> { }).place(buy(10, null));
        assertTrue(r.rejected());
        assertEquals(RejectPolicy.Kind.TRANSIENT, RejectPolicy.classify(r.rejectCode(), r.rejectMessage()));

        var api2 = new FakeKotak();
        api2.failStatus = true;
        var r2 = new KotakBroker(api2, 1000, 100, ms -> { }).place(buy(10, null));
        assertEquals("STATUS_UNKNOWN", r2.rejectCode());
        assertEquals("K1", r2.brokerOrderRef());
        assertEquals(RejectPolicy.Kind.BLOCKED, RejectPolicy.classify(r2.rejectCode(), r2.rejectMessage()), "given up, a person checks the order book");
    }

    @Test
    void realMoneyReadsTheBrokersFundsAndOpenOrdersAndNeverGuessesWhenItCannot() {
        var api = new FakeKotak();
        api.cash = 12345.5;
        api.open.add("ABC");
        var kotak = new KotakBroker(api, 1000, 100, ms -> { });
        assertTrue(kotak.requiresFunds());
        assertEquals(12345.5, kotak.availableFunds().getAsDouble());
        assertTrue(kotak.hasOpenOrder("ABC"));
        assertFalse(kotak.hasOpenOrder("XYZ"));
        api.failFunds = true;
        assertTrue(kotak.availableFunds().isEmpty(), "unreadable funds are reported as unknown, not as zero");
        assertTrue(kotak.hasOpenOrder("XYZ"), "cannot look at the order book: assume there is an open order");
        var paper = new PaperBroker(source(null), (id, etf) -> 0);
        assertFalse(paper.requiresFunds());
        assertTrue(paper.availableFunds().isEmpty());
        assertFalse(paper.hasOpenOrder("ABC"));
        var notConnected = new KotakBroker(new KotakBroker.NotConnected(), 1000, 100, ms -> { });
        assertTrue(notConnected.availableFunds().isEmpty());
        assertTrue(notConnected.hasOpenOrder("ABC"));
    }

    @Test
    void theHoldingsAreReadFromTheBrokerAndUnknownWhenItCannotBeAsked() {
        var api = new FakeKotak();
        api.held = 42;
        var kotak = new KotakBroker(api, 1000, 100, ms -> { });
        assertEquals(42, kotak.holdings("ABC").getAsLong());
        api.failFunds = true;
        assertTrue(kotak.holdings("ABC").isEmpty());
        assertTrue(new PaperBroker(source(null), (id, etf) -> 0).holdings("ABC").isEmpty());
        assertTrue(new KotakBroker(new KotakBroker.NotConnected(), 1000, 100, ms -> { }).holdings("ABC").isEmpty());
    }

    @Test
    void untilKotakIsConnectedEveryOrderIsRefusedAsNotConnected() {
        var r = new KotakBroker(new KotakBroker.NotConnected(), 1000, 100, ms -> { }).place(sell(5));
        assertTrue(r.rejected());
        assertEquals(RejectPolicy.Kind.TRANSIENT, RejectPolicy.classify(r.rejectCode(), r.rejectMessage()));
        var n = new KotakBroker.NotConnected();
        assertThrows(KotakBroker.KotakApiException.class, () -> n.status("1"));
        assertThrows(KotakBroker.KotakApiException.class, () -> n.cancel("1"));
    }

    // ---------------------------------------------------------------- refusal reading and the Angel One quote

    @Test
    void refusalsAreReadByKeyword() {
        assertEquals(RejectPolicy.Kind.FUNDS, RejectPolicy.classify(null, "Margin shortfall"));
        assertEquals(RejectPolicy.Kind.QUANTITY, RejectPolicy.classify("E5", "Invalid quantity"));
        assertEquals(RejectPolicy.Kind.PRICE, RejectPolicy.classify("E7", "Price not in tick size"));
        assertEquals(RejectPolicy.Kind.BLOCKED, RejectPolicy.classify("E9", "Security not permitted"));
        assertEquals(RejectPolicy.Kind.TRANSIENT, RejectPolicy.classify("NO_QUOTE", null));
        assertEquals(RejectPolicy.Kind.UNKNOWN, RejectPolicy.classify("???", "something else"));
        assertEquals(RejectPolicy.Kind.UNKNOWN, RejectPolicy.classify(null, null));
    }

    @Test
    void anAngelOneQuoteBecomesALiveQuoteWithASortedBook() {
        var item = new AngelOneMarketDtos.AngelOneMarketQuoteItem("NSE", "ABC-EQ", "1", 99.0, 101.0, 98.0, 99.5, 100.0, 100.1, 10L, 1000.0, 10.0,
                new AngelOneMarketDtos.AngelOneDepth(
                        List.of(new AngelOneMarketDtos.AngelOneDepthLevel(99.0, 5L, 1L), new AngelOneMarketDtos.AngelOneDepthLevel(99.5, 7L, 2L), new AngelOneMarketDtos.AngelOneDepthLevel(0.0, 0L, 0L)),
                        List.of(new AngelOneMarketDtos.AngelOneDepthLevel(100.5, 9L, 1L), new AngelOneMarketDtos.AngelOneDepthLevel(100.2, 4L, 1L))),
                110.0, 90.0);
        var q = AngelOneQuoteSource.convert(item);
        assertEquals(100.0, q.ltp());
        assertEquals(99.5, q.bids().get(0).price(), "bids best first");
        assertEquals(100.2, q.asks().get(0).price(), "asks best first");
        assertEquals(2, q.bids().size(), "an empty level is dropped");
        assertEquals(110.0, q.upperCircuit());
        assertEquals(99.5, q.previousClose());
        assertNull(AngelOneQuoteSource.convert(null));
        assertNull(AngelOneQuoteSource.convert(new AngelOneMarketDtos.AngelOneMarketQuoteItem("NSE", "X", "2", 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0L, 0.0, 0.0)));
        var plain = AngelOneQuoteSource.convert(new AngelOneMarketDtos.AngelOneMarketQuoteItem("NSE", "X", "2", 1.0, 2.0, 0.5, 1.5, 1.2, 1.1, 1L, 1.0, 1.0));
        assertTrue(plain.bids().isEmpty() && plain.asks().isEmpty());
        assertNull(plain.upperCircuit());
    }

    @Test
    void theDepthAndCircuitFieldsOfARealQuoteResponseAreRead() throws Exception {
        String json = "{\"exchange\":\"NSE\",\"tradingSymbol\":\"ABC-EQ\",\"symbolToken\":\"1\",\"ltp\":100.5,\"open\":99,\"high\":101,\"low\":98,\"close\":99.2,\"upperCircuit\":109.12,\"lowerCircuit\":89.28,"
                + "\"depth\":{\"buy\":[{\"price\":100.4,\"quantity\":10,\"orders\":2}],\"sell\":[{\"price\":100.6,\"quantity\":20,\"orders\":3}]},\"somethingNew\":1}";
        var item = new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, AngelOneMarketDtos.AngelOneMarketQuoteItem.class);
        var q = AngelOneQuoteSource.convert(item);
        assertEquals(100.6, q.asks().get(0).price());
        assertEquals(20, q.asks().get(0).quantity());
        assertEquals(89.28, q.lowerCircuit());
    }
}
