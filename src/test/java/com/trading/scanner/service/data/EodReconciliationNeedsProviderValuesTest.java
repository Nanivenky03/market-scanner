package com.trading.scanner.service.data;

import com.trading.scanner.model.CandleProcessingStatus;
import com.trading.scanner.model.CandleQualityStatus;
import com.trading.scanner.model.MarketCandle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** R07: provider data replaces a local candle only when the local one is flagged incomplete or doubtful. */
class EodReconciliationNeedsProviderValuesTest {

    private static MarketCandle candle(boolean finalized, CandleProcessingStatus processing, CandleQualityStatus quality) {
        MarketCandle c = new MarketCandle();
        c.setIsFinalized(finalized);
        c.setProcessingStatus(processing);
        c.setQualityStatus(quality);
        return c;
    }

    @Test
    @DisplayName("GIVEN a finalized RELEASED LIVE candle THEN the provider does not replace it")
    void normalLiveCandleIsKept() {
        assertThat(EodReconciliationService.needsProviderValues(
                candle(true, CandleProcessingStatus.RELEASED, CandleQualityStatus.LIVE))).isFalse();
        assertThat(EodReconciliationService.needsProviderValues(
                candle(true, CandleProcessingStatus.RELEASED, CandleQualityStatus.REPAIRED))).isFalse();
        assertThat(EodReconciliationService.needsProviderValues(
                candle(true, CandleProcessingStatus.RELEASED, CandleQualityStatus.RECONCILED))).isFalse();
    }

    @Test
    @DisplayName("GIVEN a PROVISIONAL, SUSPECT or not-finalized candle THEN the provider replaces it")
    void flaggedCandlesAreReplaced() {
        assertThat(EodReconciliationService.needsProviderValues(
                candle(true, CandleProcessingStatus.PROVISIONAL, CandleQualityStatus.LIVE))).isTrue();
        assertThat(EodReconciliationService.needsProviderValues(
                candle(true, CandleProcessingStatus.RELEASED, CandleQualityStatus.SUSPECT))).isTrue();
        assertThat(EodReconciliationService.needsProviderValues(
                candle(false, CandleProcessingStatus.RELEASED, CandleQualityStatus.LIVE))).isTrue();
        assertThat(EodReconciliationService.needsProviderValues(
                candle(true, null, CandleQualityStatus.LIVE))).isFalse();
    }
}
