package com.trading.scanner.risk;

import com.trading.scanner.risk.BrokerChargesCalculator.BrokerModel;
import com.trading.scanner.risk.model.PortfolioMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** R25: paper and live each use their own charges model; the process default is only a fallback. */
class BrokerChargesPerModeTest {

    @AfterEach
    void restoreDefaults() {
        BrokerChargesCalculator.setActiveBroker(BrokerModel.KOTAK_NEO);
    }

    @Test
    @DisplayName("GIVEN paper=KOTAK_NEO and live=ANGEL_ONE WHEN the same trade is charged THEN each mode gets its own brokerage")
    void eachModeHasItsOwnModel() {
        BrokerChargesCalculator.setActiveBroker(BrokerModel.KOTAK_NEO);
        BrokerChargesCalculator.setModelForMode(PortfolioMode.PAPER, BrokerModel.KOTAK_NEO);
        BrokerChargesCalculator.setModelForMode(PortfolioMode.LIVE, BrokerModel.ANGEL_ONE);

        double turnover = 100_000.0;
        double paper = BrokerChargesCalculator.calculateBuyLegCharges(
                turnover, BrokerChargesCalculator.modelFor(PortfolioMode.PAPER));
        double live = BrokerChargesCalculator.calculateBuyLegCharges(
                turnover, BrokerChargesCalculator.modelFor(PortfolioMode.LIVE));

        assertThat(BrokerChargesCalculator.modelFor(PortfolioMode.PAPER)).isEqualTo(BrokerModel.KOTAK_NEO);
        assertThat(BrokerChargesCalculator.modelFor(PortfolioMode.LIVE)).isEqualTo(BrokerModel.ANGEL_ONE);
        assertThat(live).isGreaterThan(paper);   // Angel One charges brokerage (Rs 20 cap), Kotak API orders none
    }

    @Test
    @DisplayName("GIVEN no per-mode model WHEN asked THEN the process default is used; a null mode also falls back")
    void fallsBackToTheProcessDefault() {
        BrokerChargesCalculator.setActiveBroker(BrokerModel.ANGEL_ONE);

        assertThat(BrokerChargesCalculator.modelFor(PortfolioMode.PAPER)).isEqualTo(BrokerModel.ANGEL_ONE);
        assertThat(BrokerChargesCalculator.modelFor(PortfolioMode.LIVE)).isEqualTo(BrokerModel.ANGEL_ONE);
        assertThat(BrokerChargesCalculator.modelFor(null)).isEqualTo(BrokerModel.ANGEL_ONE);
    }

    @Test
    @DisplayName("GIVEN per-mode models WHEN the process default is set again THEN the overrides are forgotten (no stale state between runs)")
    void settingTheDefaultClearsModeOverrides() {
        BrokerChargesCalculator.setModelForMode(PortfolioMode.LIVE, BrokerModel.SHOONYA);

        BrokerChargesCalculator.setActiveBroker(BrokerModel.KOTAK_NEO);

        assertThat(BrokerChargesCalculator.modelFor(PortfolioMode.LIVE)).isEqualTo(BrokerModel.KOTAK_NEO);
    }
}
