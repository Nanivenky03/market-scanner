package com.trading.scanner.risk;

import com.trading.scanner.risk.model.PortfolioMode;
import com.trading.scanner.risk.model.RiskEvaluationResult;
import com.trading.scanner.strategy.model.PositionSnapshot;
import com.trading.scanner.strategy.model.StrategyProposal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** R21: sizing uses each stock's own MIS multiple from the Kotak reference; unknown stocks get 1x. */
class MarginReferenceTest {

    private MarginReferenceService reference;
    private RiskEngine engine;

    @BeforeEach
    void setUp() throws IOException {
        BrokerChargesCalculator.setActiveBroker(BrokerChargesCalculator.BrokerModel.ANGEL_ONE);
        reference = new MarginReferenceService();
        reference.parse(new BufferedReader(new StringReader(
                "# comment\nsymbol,exchange,multiple\nFIVEX,NSE,5\nONEX,NSE,1\nTWOX,NSE,2\n")));
        engine = new RiskEngine();
        engine.setMarginReference(reference);
        engine.initializePortfolio(PortfolioMode.PAPER, 30000.0, LocalDate.of(2026, 11, 23));
    }

    @AfterEach
    void restore() {
        BrokerChargesCalculator.setActiveBroker(BrokerChargesCalculator.BrokerModel.KOTAK_NEO);
    }

    private static StrategyProposal proposal(String symbol, double entry, double stop) {
        return new StrategyProposal(symbol, "NSE", 2, "FCHB", "BUY", entry, stop,
                entry + (entry - stop), entry - 2.0, 100.0, Map.of("yellowCount", 0L));
    }

    private static PositionSnapshot position(String symbol, int qty, double entry, double sl) {
        return new PositionSnapshot(1, 2, symbol, "NSE", "LONG", qty, qty,
                entry, sl, entry + (entry - sl), entry - 2.0, false, LocalDateTime.now());
    }

    @Test
    @DisplayName("GIVEN a stock at 5x WHEN sized THEN required margin is trade value / 5")
    void fiveTimesStockUsesFiveTimesLeverage() {
        RiskEvaluationResult result = engine.evaluateProposal(proposal("FIVEX", 100.0, 99.0), PortfolioMode.PAPER);

        assertThat(result.approved()).isTrue();
        assertThat(result.requiredMargin()).isEqualTo(result.allocatedQuantity() * 100.0 / 5.0, org.assertj.core.data.Offset.offset(0.01));
    }

    @Test
    @DisplayName("GIVEN a stock at 1x WHEN the risk-sized quantity would need more margin than the cash THEN quantity is cut to what 1x allows")
    void oneTimesStockIsLimitedByCash() {
        // risk 450 / 1 per share -> 450 shares by risk; at Rs 100 that is Rs 45,000 turnover. 5x allows it (9,000 margin),
        // 1x does not (needs 45,000 margin against 30,000 capital).
        RiskEvaluationResult five = engine.evaluateProposal(proposal("FIVEX", 100.0, 99.0), PortfolioMode.PAPER);
        RiskEvaluationResult one = engine.evaluateProposal(proposal("ONEX", 100.0, 99.0), PortfolioMode.PAPER);

        assertThat(five.allocatedQuantity()).isGreaterThan(one.allocatedQuantity());
        assertThat(one.requiredMargin()).isLessThanOrEqualTo(30000.0);
    }

    @Test
    @DisplayName("GIVEN a stock missing from the reference WHEN sized THEN it is treated as 1x, not as the 5x fallback")
    void unknownStockGetsOneTimes() {
        assertThat(engine.leverageFor("NOTLISTED")).isEqualTo(1.0);
        assertThat(engine.leverageFor("FIVEX")).isEqualTo(5.0);
        assertThat(engine.leverageFor("TWOX")).isEqualTo(2.0);
    }

    @Test
    @DisplayName("GIVEN no margin reference wired (unit-test engine) WHEN sized THEN the 5x fallback applies")
    void withoutAReferenceTheFallbackApplies() {
        RiskEngine bare = new RiskEngine();
        assertThat(bare.leverageFor("ANYTHING")).isEqualTo(RiskEngine.INTRADAY_LEVERAGE_FACTOR);
    }

    @Test
    @DisplayName("GIVEN open positions at different multiples WHEN committed margin is computed THEN each uses its own multiple")
    void committedMarginUsesEachPositionsOwnMultiple() {
        engine.recordTradeExecuted(PortfolioMode.PAPER, "FIVEX", position("FIVEX", 100, 100.0, 99.0));   // 10,000 / 5 = 2,000
        engine.recordTradeExecuted(PortfolioMode.PAPER, "ONEX", position("ONEX", 50, 100.0, 99.0));      // 5,000 / 1 = 5,000

        double committed = engine.getPortfolioState(PortfolioMode.PAPER).calculateTotalCommittedMargin(engine::leverageFor);

        assertThat(committed).isEqualTo(7000.0, org.assertj.core.data.Offset.offset(0.01));
    }

    @Test
    @DisplayName("GIVEN the bundled Kotak table WHEN loaded THEN well-known stocks and 1x stocks are read correctly")
    void bundledTableLoads() {
        MarginReferenceService bundled = new MarginReferenceService();
        bundled.load();

        assertThat(bundled.size()).isGreaterThan(1000);
        assertThat(bundled.multipleFor("RELIANCE", "NSE")).isEqualTo(5.0);
        assertThat(bundled.multipleFor("YESBANK", "NSE")).isEqualTo(2.0);
        assertThat(bundled.multipleFor("TATACAP", "NSE")).isEqualTo(1.0);
        assertThat(bundled.multipleFor("reliance", "nse")).isEqualTo(5.0);   // case-insensitive
    }

    @Test
    @DisplayName("GIVEN a malformed or out-of-range line WHEN parsed THEN loading fails (no silent partial table)")
    void badLinesFailTheLoad() {
        MarginReferenceService service = new MarginReferenceService();

        assertThatThrownBy(() -> service.parse(new BufferedReader(new StringReader("ABC,NSE,12\n"))))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> service.parse(new BufferedReader(new StringReader("ABC,NSE\n"))))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> service.parse(new BufferedReader(new StringReader("ABC,NSE,0.5\n"))))
                .isInstanceOf(IOException.class);
    }
}
