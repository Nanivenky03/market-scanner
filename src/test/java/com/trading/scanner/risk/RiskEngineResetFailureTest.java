package com.trading.scanner.risk;

import com.trading.scanner.risk.model.PortfolioMode;
import com.trading.scanner.risk.model.PortfolioState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RiskEngineResetFailureTest {

    @SuppressWarnings("unchecked")
    private static Map<PortfolioMode, PortfolioState> portfolios(RiskEngine engine) {
        return (Map<PortfolioMode, PortfolioState>) ReflectionTestUtils.getField(engine, "portfolios");
    }

    @Test
    @DisplayName("GIVEN a portfolio whose reset throws WHEN resetForNewDay THEN the failure is surfaced and the other portfolio is still reset")
    void failedResetIsSurfacedAndOtherPortfolioStillReset() {
        RiskEngine engine = new RiskEngine();
        LocalDate yesterday = LocalDate.of(2026, 11, 20);
        LocalDate today = LocalDate.of(2026, 11, 23);

        PortfolioState broken = mock(PortfolioState.class);
        when(broken.getMode()).thenReturn(PortfolioMode.PAPER);
        when(broken.getTradingDate()).thenReturn(yesterday);
        when(broken.getCurrentCapital()).thenReturn(30000.0);
        doThrow(new IllegalStateException("boom")).when(broken).resetForNewDay(any(), anyDouble());

        PortfolioState healthy = mock(PortfolioState.class);
        when(healthy.getMode()).thenReturn(PortfolioMode.LIVE);
        when(healthy.getTradingDate()).thenReturn(yesterday);
        when(healthy.getCurrentCapital()).thenReturn(30000.0);

        portfolios(engine).put(PortfolioMode.PAPER, broken);
        portfolios(engine).put(PortfolioMode.LIVE, healthy);

        assertThatThrownBy(() -> engine.resetForNewDay(today))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PAPER");

        verify(healthy).resetForNewDay(today, 30000.0);
    }

    @Test
    @DisplayName("GIVEN the same date WHEN resetForNewDay THEN nothing is reset and nothing throws (mid-day restart)")
    void sameDateDoesNotReset() {
        RiskEngine engine = new RiskEngine();
        LocalDate today = LocalDate.of(2026, 11, 23);
        PortfolioState state = mock(PortfolioState.class);
        when(state.getMode()).thenReturn(PortfolioMode.PAPER);
        when(state.getTradingDate()).thenReturn(today);
        portfolios(engine).put(PortfolioMode.PAPER, state);

        engine.resetForNewDay(today);

        verify(state, never()).resetForNewDay(any(), anyDouble());
        assertThat(portfolios(engine)).containsKey(PortfolioMode.PAPER);
    }
}
