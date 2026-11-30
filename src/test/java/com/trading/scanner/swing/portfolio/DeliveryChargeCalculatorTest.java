package com.trading.scanner.swing.portfolio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DeliveryChargeCalculatorTest {

    private final DeliveryChargeCalculator kotak = DeliveryChargeCalculator.kotak();

    @Test
    void aDeliveryBuyPaysSttStampAndFees() {
        // Rs 1,00,000: STT 100 + stamp 15 + (exchange 2.97 + SEBI 0.10) * 1.18 GST
        assertEquals(100 + 15 + 3.07 * 1.18, kotak.buy(100000), 1e-9);
    }

    @Test
    void aDeliverySellPaysSttFeesAndTheDpCharge() {
        assertEquals(100 + 3.07 * 1.18 + 15.34, kotak.sell(100000), 1e-9);
        assertEquals(15.34, kotak.dpCharge(), 1e-9);
    }

    @Test
    void aDebtEtfPaysNoSttAndTheSameDpCharge() {
        assertEquals(15 + 3.07 * 1.18, kotak.etfBuy(100000), 1e-9);
        assertEquals(3.07 * 1.18 + 15.34, kotak.etfSell(100000), 1e-9);
        assertTrue(kotak.etfBuy(100000) < kotak.buy(100000));
    }

    @Test
    void theDpChargeIsConfigurable() {
        assertEquals(kotak.sell(5000) - 15.34 + 20, new DeliveryChargeCalculator(20).sell(5000), 1e-9);
    }

    @Test
    void slippageFollowsLiquidityAndUnknownIsTheWorstCase() {
        assertEquals(0.0015, DeliveryChargeCalculator.slippage(1e8));
        assertEquals(0.0015, DeliveryChargeCalculator.slippage(5e9));
        assertEquals(0.003, DeliveryChargeCalculator.slippage(9.99e7));
        assertEquals(0.003, DeliveryChargeCalculator.slippage(3e7));
        assertEquals(0.005, DeliveryChargeCalculator.slippage(2.99e7));
        assertEquals(0.005, DeliveryChargeCalculator.slippage(null));
    }
}
