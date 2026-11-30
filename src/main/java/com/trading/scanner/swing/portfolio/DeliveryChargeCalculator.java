package com.trading.scanner.swing.portfolio;

/**
 * Statutory and broker charges of a DELIVERY (CNC) trade at Kotak Neo with API brokerage of Rs 0. Not the intraday calculator: delivery pays
 * STT of 0.1% on both sides. Figures are those of the research engine; the DP charge (per sell of a scrip per day, GST included) is still to be
 * confirmed with Kotak when the account is opened.
 */
public final class DeliveryChargeCalculator {

    public static final double STT = 0.001;
    public static final double STAMP_DUTY_BUY = 0.00015;
    public static final double EXCHANGE_FEE = 0.0000297;
    public static final double SEBI_FEE = 0.000001;
    public static final double GST = 0.18;
    public static final double KOTAK_DP_CHARGE = 13.0 * 1.18;
    /** A debt ETF (the liquid ETF used for parking) pays no STT; its transaction fee is slightly higher. */
    static final double ETF_FEES = 0.0000307;

    private final double dpCharge;

    public DeliveryChargeCalculator(double dpChargeIncludingGst) {
        this.dpCharge = dpChargeIncludingGst;
    }

    public static DeliveryChargeCalculator kotak() {
        return new DeliveryChargeCalculator(KOTAK_DP_CHARGE);
    }

    public double dpCharge() {
        return dpCharge;
    }

    public double buy(double value) {
        return value * (STT + STAMP_DUTY_BUY) + value * (EXCHANGE_FEE + SEBI_FEE) * (1 + GST);
    }

    public double sell(double value) {
        return value * STT + value * (EXCHANGE_FEE + SEBI_FEE) * (1 + GST) + dpCharge;
    }

    public double etfBuy(double value) {
        return value * STAMP_DUTY_BUY + value * ETF_FEES * (1 + GST);
    }

    public double etfSell(double value) {
        return value * ETF_FEES * (1 + GST) + dpCharge;
    }

    /** Slippage by liquidity: average daily turnover under Rs 3 crore 0.5%, under Rs 10 crore 0.3%, otherwise 0.15%; unknown turnover is treated as the least liquid. */
    public static double slippage(Double avgTurnover60) {
        return avgTurnover60 == null || avgTurnover60 < 3e7 ? 0.005 : avgTurnover60 < 1e8 ? 0.003 : 0.0015;
    }
}
