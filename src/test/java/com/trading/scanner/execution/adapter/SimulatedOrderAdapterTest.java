package com.trading.scanner.execution.adapter;

import com.trading.scanner.execution.adapter.model.*;
import com.trading.scanner.model.SimulatedOrder;
import com.trading.scanner.repository.SimulatedOrderRepository;
import com.trading.scanner.risk.model.PortfolioMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SimulatedOrderAdapterTest {

    @Mock
    private SimulatedOrderRepository simulatedOrderRepository;

    private SimulatedOrderAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new SimulatedOrderAdapter(simulatedOrderRepository);
        lenient().when(simulatedOrderRepository.save(any(SimulatedOrder.class))).thenAnswer(invocation -> {
            SimulatedOrder order = invocation.getArgument(0);
            if (order.getId() == null) {
                order.setId(101);
            }
            return order;
        });
    }

    @Test
    @DisplayName("Identifies PAPER portfolio mode")
    void getSupportedMode_shouldReturnPaper() {
        assertEquals(PortfolioMode.PAPER, adapter.getSupportedMode());
    }

    @Test
    @DisplayName("Places MARKET buy order with liquid-tier slippage (3 bps of price) and statutory charges")
    void placeOrder_marketBuy_shouldFillWithSlippageAndCharges() {
        OrderRequest req = OrderRequest.marketBuy("INFY", "NSE", 100, 1500.0, 2, 1);

        OrderResponse resp = adapter.placeOrder(req);

        assertTrue(resp.success());
        assertEquals(OrderStatusType.FILLED, resp.orderStatus());
        assertEquals(100, resp.filledQuantity());
        // INFY is in the liquid tier: 3 bps of 1500 = 0.45 -> 1500.45
        assertEquals(1500.45, resp.averageFillPrice());
        assertEquals(0.45, resp.slippage());
        assertNotNull(resp.statutoryCharges());
        assertTrue(resp.statutoryCharges() > 0.0);
        assertNotNull(resp.brokerOrderId());
        assertTrue(resp.brokerOrderId().startsWith("SIM_ORD_"));
    }

    @Test
    @DisplayName("Places resting STOPLOSS_MARKET order and stores in resting order map")
    void placeOrder_restingStopLoss_shouldStoreInPendingState() {
        OrderRequest slReq = OrderRequest.restingStopLoss("INFY", "NSE", 100, 1485.0, 2, 1, 101);

        OrderResponse resp = adapter.placeOrder(slReq);

        assertTrue(resp.success());
        assertEquals(OrderStatusType.PENDING_TRIGGER, resp.orderStatus());
        assertEquals(0, resp.filledQuantity());

        assertTrue(adapter.getActiveRestingOrders().containsKey(resp.brokerOrderId()));
        SimulatedOrderAdapter.RestingOrderState resting = adapter.getActiveRestingOrders().get(resp.brokerOrderId());
        assertEquals("INFY", resting.symbol());
        assertEquals(1485.0, resting.triggerPrice());
        assertEquals(100, resting.quantity());
    }

    @Test
    @DisplayName("Modifies resting order trigger price and quantity")
    void modifyOrder_priceAndQuantity_shouldUpdateRestingState() {
        OrderRequest slReq = OrderRequest.restingStopLoss("TCS", "NSE", 50, 3400.0, 2, 1, 102);
        OrderResponse placed = adapter.placeOrder(slReq);
        String orderId = placed.brokerOrderId();

        OrderModifyRequest modifyReq = OrderModifyRequest.reduceQuantityAndMoveStop(orderId, "TCS", 25, 3450.0);
        OrderResponse modResp = adapter.modifyOrder(modifyReq);

        assertTrue(modResp.success());
        assertEquals(OrderStatusType.SUBMITTED, modResp.orderStatus());

        SimulatedOrderAdapter.RestingOrderState updated = adapter.getActiveRestingOrders().get(orderId);
        assertEquals(25, updated.quantity());
        assertEquals(3450.0, updated.triggerPrice());
    }

    @Test
    @DisplayName("Executes atomic Modify-to-Market transformation, removing resting order and filling at market")
    void modifyOrder_modifyToMarket_shouldExecuteImmediateFill() {
        OrderRequest slReq = OrderRequest.restingStopLoss("RELIANCE", "NSE", 40, 2450.0, 2, 1, 103);
        OrderResponse placed = adapter.placeOrder(slReq);
        String orderId = placed.brokerOrderId();

        OrderModifyRequest toMarket = OrderModifyRequest.modifyToMarket(orderId, "RELIANCE", 2480.0, "WIND_DOWN_1445");
        OrderResponse filledResp = adapter.modifyOrder(toMarket);

        assertTrue(filledResp.success());
        assertEquals(OrderStatusType.FILLED, filledResp.orderStatus());
        assertEquals(40, filledResp.filledQuantity());
        // RELIANCE is liquid: 3 bps of 2480 = 0.744, rounded up to the 0.05 tick = 0.75 -> 2479.25
        assertEquals(2479.25, filledResp.averageFillPrice());
        assertNotNull(filledResp.statutoryCharges());

        // Resting order must be completely removed to prevent reverse position double-fill
        assertFalse(adapter.getActiveRestingOrders().containsKey(orderId));
    }

    @Test
    @DisplayName("checkRestingTriggers automatically fills when incoming LTP breaches trigger price")
    void checkRestingTriggers_whenPriceBreachesTrigger_shouldConvertAndFill() {
        OrderRequest slReq = OrderRequest.restingStopLoss("HDFCBANK", "NSE", 80, 1600.0, 2, 1, 104);
        OrderResponse placed = adapter.placeOrder(slReq);
        String orderId = placed.brokerOrderId();

        // 1. Tick at 1605 (above SL) -> should not trigger
        List<OrderResponse> noTriggers = adapter.checkRestingTriggers("HDFCBANK", 1605.0);
        assertTrue(noTriggers.isEmpty());
        assertTrue(adapter.getActiveRestingOrders().containsKey(orderId));

        // 2. Tick at 1599.50 (drops below SL 1600) -> must trigger
        List<OrderResponse> triggered = adapter.checkRestingTriggers("HDFCBANK", 1599.50);
        assertEquals(1, triggered.size());
        assertEquals(OrderStatusType.FILLED, triggered.get(0).orderStatus());
        assertEquals(80, triggered.get(0).filledQuantity());

        // Order removed from resting map
        assertFalse(adapter.getActiveRestingOrders().containsKey(orderId));
    }

    @Test
    @DisplayName("rehydratePendingOrdersFromDb reloads resting PENDING_TRIGGER orders on crash recovery")
    void rehydratePendingOrdersFromDb_shouldRestoreRestingOrders() {
        SimulatedOrder pendingOrder = SimulatedOrder.builder()
                .id(999)
                .brokerOrderId("SIM_ORD_PENDING_1")
                .symbol("WIPRO")
                .exchange("NSE")
                .transactionType("SELL")
                .quantity(50)
                .triggerPrice(450.0)
                .orderStatus("PENDING_TRIGGER")
                .placedAt(java.time.LocalDateTime.now().toString())
                .build();

        when(simulatedOrderRepository.findByOrderStatus("PENDING_TRIGGER"))
                .thenReturn(List.of(pendingOrder));

        int rehydrated = adapter.rehydratePendingOrdersFromDb();
        assertEquals(1, rehydrated);
        assertTrue(adapter.getActiveRestingOrders().containsKey("SIM_ORD_PENDING_1"));
        assertEquals(450.0, adapter.getActiveRestingOrders().get("SIM_ORD_PENDING_1").triggerPrice());
    }

    @Test
    @DisplayName("R23: a stock outside the liquid list pays the 'other' tier (6 bps), a liquid one 3 bps, never less than one tick")
    void slippageDependsOnTheLiquidityTier() {
        assertEquals(0.60, adapter.slippagePerShare("NOTAREALLISTEDSTOCK", 1000.0));   // 6 bps of 1000
        assertEquals(0.30, adapter.slippagePerShare("INFY", 1000.0));                  // 3 bps of 1000
        assertEquals(0.05, adapter.slippagePerShare("INFY", 10.0));                    // 0.003 -> one tick
        assertEquals(0.05, adapter.slippagePerShare(null, 10.0));
    }

    @Test
    @DisplayName("R23: the slippage rates are configurable")
    void slippageRatesAreConfigurable() {
        org.springframework.test.util.ReflectionTestUtils.setField(adapter, "otherSlippageBps", 10.0);
        org.springframework.test.util.ReflectionTestUtils.setField(adapter, "liquidSlippageBps", 1.0);

        assertEquals(1.00, adapter.slippagePerShare("NOTAREALLISTEDSTOCK", 1000.0));
        assertEquals(0.10, adapter.slippagePerShare("INFY", 1000.0));
    }

    @Test
    @DisplayName("R24: fill timestamps come from the TimeProvider and the delay is request-to-fill")
    void fillUsesTheTimeProviderAndRecordsTheDelay() {
        com.trading.scanner.config.TimeProvider time = org.mockito.Mockito.mock(com.trading.scanner.config.TimeProvider.class);
        java.time.LocalDateTime fillTime = java.time.LocalDateTime.of(2026, 11, 24, 9, 31, 2, 250_000_000);
        org.mockito.Mockito.when(time.nowDateTime()).thenReturn(fillTime);
        adapter.setTimeProvider(time);

        OrderRequest req = OrderRequest.marketBuy("INFY", "NSE", 10, 1500.0, 2, 1).toBuilder()
                .requestedAt(fillTime.minusNanos(180_000_000L)).build();
        adapter.placeOrder(req);

        org.mockito.ArgumentCaptor<com.trading.scanner.model.SimulatedOrder> captor =
                org.mockito.ArgumentCaptor.forClass(com.trading.scanner.model.SimulatedOrder.class);
        org.mockito.Mockito.verify(simulatedOrderRepository).save(captor.capture());
        assertEquals(180, captor.getValue().getExecutionLatencyMs());
        assertEquals(fillTime.toString(), captor.getValue().getFilledAt());
    }
}
