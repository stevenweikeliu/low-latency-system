package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class OrderEventTest {

    private static OrderEvent event(long quantity) {
        OrderEvent event = new OrderEvent();
        event.reset();
        event.quantity = quantity;
        return event;
    }

    @Test
    void tracksRemainingQuantityAcrossMultipleFills() {
        OrderEvent event = event(100L);

        event.setExecutionResult(2_000_000L, 40L, 1L, 100L);
        event.incResultCount();

        assertThat(event.remainingQty()).isEqualTo(60L);
        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);

        event.setExecutionResult(2_000_100L, 60L, 2L, 200L);
        event.incResultCount();

        assertThat(event.remainingQty()).isZero();
        assertThat(event.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
    }

    @Test
    void newOrderResultDefaultsRemainingQuantityToOrderQuantity() {
        OrderEvent event = event(100L);

        event.setNewOrderResult();
        event.incResultCount();

        assertThat(event.remainingQty()).isEqualTo(100L);
        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_NEW_ORDER);
    }

    @Test
    void storesModifiedAndRejectedResultDetails() {
        OrderEvent event = event(100L);

        event.setModifiedResult(60L);
        event.incResultCount();
        event.setRejectedResult(OrderEvent.RejectionReason.INVALID_QUANTITY);
        event.incResultCount();

        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_MODIFIED);
        assertThat(event.remainingQty()).isEqualTo(60L);
        assertThat(event.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(event.failureReason(1))
                .isEqualTo(OrderEvent.RejectionReason.INVALID_QUANTITY);
    }

    @Test
    void reportsResultCapacityUntilAllSixteenSlotsAreUsed() {
        OrderEvent event = event(1_000L);
        assertThat(event.hasResultCapacity()).isTrue();

        for (int i = 0; i < 15; i++) {
            event.setExecutionResult(2_000_000L + i, 10L, i, 100L);
            event.incResultCount();
        }
        assertThat(event.hasResultCapacity()).isTrue();

        event.setExecutionResult(2_000_015L, 10L, 15, 100L);
        event.incResultCount();
        assertThat(event.hasResultCapacity()).isFalse();
    }

    @Test
    void ignoresResultsBeyondTheSixteenSlotLimit() {
        OrderEvent event = event(1_000L);
        for (int i = 0; i < 16; i++) {
            event.setExecutionResult(2_000_000L + i, 10L, i, 100L);
            event.incResultCount();
        }

        assertThatCode(() -> {
            event.setExecutionResult(2_000_100L, 10L, 99L, 100L);
            event.setNewOrderResult();
            event.setCancelled();
            event.setModifiedResult(10L);
            event.setRejectedResult(OrderEvent.RejectionReason.ORDER_NOT_FOUND);
            event.incResultCount();
        }).doesNotThrowAnyException();

        assertThat(event.resultCount()).isEqualTo(16);
        assertThat(event.restingOrderId(15)).isEqualTo(15L);
        assertThat(event.executedPriceTicks(15)).isEqualTo(2_000_015L);
    }
}
