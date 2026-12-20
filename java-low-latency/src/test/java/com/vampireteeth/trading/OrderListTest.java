package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OrderListTest {

    @Test
    void emptyListHasZeroSizeAndVolume() {
        var list = new OrderList();

        assertThat(list.isEmpty()).isTrue();
        assertThat(list.size()).isZero();
        assertThat(list.totalVolume()).isZero();
        assertThat(list.head()).isEqualTo(-1);
        assertThat(list.tail()).isEqualTo(-1);
    }

    @Test
    void addAppendsOrderAndExposesAllFields() {
        var list = new OrderList();

        int first = list.add(101L, 10L, 1001L);
        int second = list.add(102L, 20L, 1002L);

        assertThat(first).isEqualTo(0);
        assertThat(second).isEqualTo(1);
        assertThat(list.isEmpty()).isFalse();
        assertThat(list.size()).isEqualTo(2);
        assertThat(list.head()).isEqualTo(first);
        assertThat(list.tail()).isEqualTo(second);
        assertThat(list.totalVolume()).isEqualTo(30L);
        assertThat(list.peekHeadOrderId()).isEqualTo(101L);
        assertThat(list.peekHeadQuantity()).isEqualTo(10L);
        assertThat(list.peekHeadClientId()).isEqualTo(1001L);
        assertThat(list.orderId(first)).isEqualTo(101L);
        assertThat(list.quantity(first)).isEqualTo(10L);
        assertThat(list.clientId(first)).isEqualTo(1001L);
        assertThat(list.orderId(second)).isEqualTo(102L);
        assertThat(list.quantity(second)).isEqualTo(20L);
        assertThat(list.clientId(second)).isEqualTo(1002L);
    }

    @Test
    void removeHeadPreservesRemainingFifoAndVolume() {
        var list = new OrderList();
        int first = list.add(1L, 10L, 100L);
        int second = list.add(2L, 20L, 200L);
        int third = list.add(3L, 30L, 300L);

        assertThat(list.remove(first)).isEqualTo(1L);

        assertThat(list.size()).isEqualTo(2);
        assertThat(list.totalVolume()).isEqualTo(50L);
        assertThat(list.head()).isEqualTo(second);
        assertThat(list.tail()).isEqualTo(third);
        assertThat(list.peekHeadOrderId()).isEqualTo(2L);
        assertThat(list.peekHeadQuantity()).isEqualTo(20L);
        assertThat(list.peekHeadClientId()).isEqualTo(200L);
        assertDrainsTo(list, 2L, 3L);
    }

    @Test
    void removeMiddlePreservesFifoAndVolume() {
        var list = new OrderList();
        int first = list.add(1L, 10L, 100L);
        int second = list.add(2L, 20L, 200L);
        int third = list.add(3L, 30L, 300L);
        int fourth = list.add(4L, 40L, 400L);

        assertThat(list.remove(second)).isEqualTo(2L);

        assertThat(list.size()).isEqualTo(3);
        assertThat(list.totalVolume()).isEqualTo(80L);
        assertThat(list.head()).isEqualTo(first);
        assertThat(list.tail()).isEqualTo(fourth);
        assertThat(list.peekHeadOrderId()).isEqualTo(1L);
        assertThat(list.peekHeadQuantity()).isEqualTo(10L);
        assertThat(list.peekHeadClientId()).isEqualTo(100L);
        assertDrainsTo(list, 1L, 3L, 4L);
    }

    @Test
    void removeTailPreservesFifoAndUpdatesTail() {
        var list = new OrderList();
        int first = list.add(1L, 10L, 100L);
        int second = list.add(2L, 20L, 200L);
        int third = list.add(3L, 30L, 300L);

        assertThat(list.remove(third)).isEqualTo(3L);

        assertThat(list.size()).isEqualTo(2);
        assertThat(list.totalVolume()).isEqualTo(30L);
        assertThat(list.head()).isEqualTo(first);
        assertThat(list.tail()).isEqualTo(second);
        assertThat(list.peekHeadOrderId()).isEqualTo(1L);
        assertThat(list.peekHeadQuantity()).isEqualTo(10L);
        assertThat(list.peekHeadClientId()).isEqualTo(100L);
        assertDrainsTo(list, 1L, 2L);
    }

    @Test
    void removingOnlyOrderEmptiesList() {
        var list = new OrderList();
        int slot = list.add(1L, 10L, 100L);

        assertThat(list.remove(slot)).isEqualTo(1L);

        assertThat(list.isEmpty()).isTrue();
        assertThat(list.size()).isZero();
        assertThat(list.totalVolume()).isZero();
        assertThat(list.head()).isEqualTo(-1);
        assertThat(list.tail()).isEqualTo(-1);

        assertThat(list.add(2L, 20L, 200L)).isEqualTo(slot);
        assertDrainsTo(list, 2L);
    }

    @Test
    void freeListReusesRemovedSlotsBeforeUnusedSlots() {
        var list = new OrderList();
        int first = list.add(101L, 10L, 1001L);
        int second = list.add(102L, 20L, 1002L);
        int third = list.add(103L, 30L, 1003L);

        assertThat(list.remove(second)).isEqualTo(102L);
        assertThat(list.remove(first)).isEqualTo(101L);

        assertThat(list.add(104L, 40L, 1004L)).isEqualTo(first);
        assertThat(list.add(105L, 50L, 1005L)).isEqualTo(second);
        assertThat(list.add(106L, 60L, 1006L)).isEqualTo(3);

        assertThat(list.size()).isEqualTo(4);
        assertThat(list.totalVolume()).isEqualTo(180L);
        assertThat(list.head()).isEqualTo(third);
        assertThat(list.tail()).isEqualTo(3);
        assertThat(list.orderId(first)).isEqualTo(104L);
        assertThat(list.quantity(first)).isEqualTo(40L);
        assertThat(list.clientId(first)).isEqualTo(1004L);
        assertThat(list.orderId(second)).isEqualTo(105L);
        assertThat(list.quantity(second)).isEqualTo(50L);
        assertThat(list.clientId(second)).isEqualTo(1005L);
        assertDrainsTo(list, 103L, 104L, 105L, 106L);
    }

    @Test
    void updateQuantityAdjustsVolumeWithoutChangingOrder() {
        var list = new OrderList();
        list.add(1L, 10L, 100L);
        int middle = list.add(2L, 20L, 200L);
        int last = list.add(3L, 30L, 300L);

        list.updateQuantity(middle, 5L);

        assertThat(list.quantity(middle)).isEqualTo(5L);
        assertThat(list.totalVolume()).isEqualTo(45L);
        assertThat(list.size()).isEqualTo(3);
        assertThat(list.head()).isEqualTo(0);
        assertThat(list.tail()).isEqualTo(last);
        assertThat(list.peekHeadOrderId()).isEqualTo(1L);

        list.updateQuantity(middle, 25L);

        assertThat(list.quantity(middle)).isEqualTo(25L);
        assertThat(list.totalVolume()).isEqualTo(65L);
        assertDrainsTo(list, 1L, 2L, 3L);
    }

    @Test
    void moveToTailMovesHeadAndPreservesVolume() {
        var list = new OrderList();
        int first = list.add(1L, 10L, 100L);
        int second = list.add(2L, 20L, 200L);
        int third = list.add(3L, 30L, 300L);

        list.moveToTail(first);

        assertThat(list.size()).isEqualTo(3);
        assertThat(list.totalVolume()).isEqualTo(60L);
        assertThat(list.head()).isEqualTo(second);
        assertThat(list.tail()).isEqualTo(first);
        assertThat(list.orderId(first)).isEqualTo(1L);
        assertThat(list.quantity(first)).isEqualTo(10L);
        assertThat(list.clientId(first)).isEqualTo(100L);
        assertDrainsTo(list, 2L, 3L, 1L);
    }

    @Test
    void moveToTailMovesMiddleWithoutChangingOthers() {
        var list = new OrderList();
        int first = list.add(1L, 10L, 100L);
        int second = list.add(2L, 20L, 200L);
        int third = list.add(3L, 30L, 300L);
        int fourth = list.add(4L, 40L, 400L);

        list.moveToTail(second);

        assertThat(list.size()).isEqualTo(4);
        assertThat(list.totalVolume()).isEqualTo(100L);
        assertThat(list.head()).isEqualTo(first);
        assertThat(list.tail()).isEqualTo(second);
        assertThat(list.peekHeadOrderId()).isEqualTo(1L);
        assertDrainsTo(list, 1L, 3L, 4L, 2L);
    }

    @Test
    void moveToTailIsNoOpForTailAndSingleOrder() {
        var list = new OrderList();
        int first = list.add(1L, 10L, 100L);
        int second = list.add(2L, 20L, 200L);

        list.moveToTail(second);
        list.moveToTail(first);
        list.moveToTail(first);

        assertThat(list.size()).isEqualTo(2);
        assertThat(list.totalVolume()).isEqualTo(30L);
        assertThat(list.head()).isEqualTo(second);
        assertThat(list.tail()).isEqualTo(first);
        assertDrainsTo(list, 2L, 1L);
    }

    @Test
    void rejectsOrderWhenCapacityIsReachedAndReusesFreedSlot() {
        var list = new OrderList();
        for (long id = 1L; id <= 512L; id++) {
            assertThat(list.add(id, 1L, id + 1000L)).isEqualTo((int) (id - 1L));
        }

        assertThat(list.add(513L, 1L, 1513L)).isEqualTo(-1);
        assertThat(list.size()).isEqualTo(512);
        assertThat(list.totalVolume()).isEqualTo(512L);
        assertThat(list.peekHeadOrderId()).isEqualTo(1L);
        assertThat(list.peekHeadQuantity()).isEqualTo(1L);
        assertThat(list.peekHeadClientId()).isEqualTo(1001L);

        int head = list.head();
        assertThat(list.remove(head)).isEqualTo(1L);
        assertThat(list.add(513L, 2L, 1513L)).isEqualTo(head);
        assertThat(list.size()).isEqualTo(512);
        assertThat(list.totalVolume()).isEqualTo(513L);
    }

    @Test
    void resetClearsNonEmptyListAndRestoresAllSlots() {
        var list = new OrderList();
        for (long id = 1L; id <= 10L; id++) {
            list.add(id, id, id + 100L);
        }
        list.remove(0);
        list.remove(3);

        list.reset();

        assertThat(list.isEmpty()).isTrue();
        assertThat(list.size()).isZero();
        assertThat(list.totalVolume()).isZero();
        assertThat(list.head()).isEqualTo(-1);
        assertThat(list.tail()).isEqualTo(-1);

        for (long id = 1L; id <= 512L; id++) {
            assertThat(list.add(id, 1L, id + 1000L)).isNotNegative();
        }
        assertThat(list.size()).isEqualTo(512);
        assertThat(list.totalVolume()).isEqualTo(512L);
        assertThat(list.head()).isEqualTo(0);
        assertThat(list.tail()).isEqualTo(511);
        assertThat(list.peekHeadOrderId()).isEqualTo(1L);

        for (long expected = 1L; expected <= 512L; expected++) {
            assertThat(list.peekHeadOrderId()).isEqualTo(expected);
            assertThat(list.remove(list.head())).isEqualTo(expected);
        }
        assertThat(list.isEmpty()).isTrue();
    }

    @Test
    void churnPastCapacityAfterResetMaintainsFifoAndVolume() {
        var list = new OrderList();
        for (long id = 1L; id <= 100L; id++) {
            list.add(id, 1L, id);
        }
        list.reset();

        for (long id = 1L; id <= 512L; id++) {
            assertThat(list.add(id, 1L, id)).isNotNegative();
        }
        for (long nextId = 513L; nextId <= 2512L; nextId++) {
            assertThat(list.remove(list.head())).isEqualTo(nextId - 512L);
            assertThat(list.add(nextId, 1L, nextId)).isNotNegative();
        }

        assertThat(list.size()).isEqualTo(512);
        assertThat(list.totalVolume()).isEqualTo(512L);
        assertThat(list.head()).isNotEqualTo(-1);
        assertThat(list.tail()).isNotEqualTo(-1);
        assertThat(list.peekHeadOrderId()).isEqualTo(2001L);
        for (long expected = 2001L; expected <= 2512L; expected++) {
            assertThat(list.peekHeadOrderId()).isEqualTo(expected);
            assertThat(list.peekHeadQuantity()).isEqualTo(1L);
            assertThat(list.remove(list.head())).isEqualTo(expected);
        }
        assertThat(list.isEmpty()).isTrue();
        assertThat(list.size()).isZero();
        assertThat(list.totalVolume()).isZero();
        assertThat(list.head()).isEqualTo(-1);
        assertThat(list.tail()).isEqualTo(-1);
    }

    private static void assertDrainsTo(OrderList list, long... expectedOrderIds) {
        for (long expectedOrderId : expectedOrderIds) {
            assertThat(list.peekHeadOrderId()).isEqualTo(expectedOrderId);
            assertThat(list.remove(list.head())).isEqualTo(expectedOrderId);
        }
        assertThat(list.isEmpty()).isTrue();
        assertThat(list.size()).isZero();
        assertThat(list.totalVolume()).isZero();
        assertThat(list.head()).isEqualTo(-1);
        assertThat(list.tail()).isEqualTo(-1);
    }
}
