package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PriceLevelTest {

    private static final long PRICE_TICKS = 2_000_000L;

    @Test
    void addsOrdersAndExposesTheHeadFields() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);

        assertThat(level.addOrder(1, 10, 100)).isTrue();

        assertThat(level.getOrderCount()).isEqualTo(1);
        assertThat(level.getTotalVolume()).isEqualTo(10);
        assertThat(level.getPriceTicks()).isEqualTo(PRICE_TICKS);
        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        assertThat(level.peekHeadQuantity()).isEqualTo(10);
        assertThat(level.peekHeadClientId()).isEqualTo(100);
    }

    @Test
    void keepsFifoOrderWithinTheLevel() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        level.addOrder(1, 10, 100);
        level.addOrder(2, 20, 200);
        level.addOrder(3, 30, 300);

        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        level.removeHead();
        assertThat(level.peekHeadOrderId()).isEqualTo(2);
        level.removeHead();
        assertThat(level.peekHeadOrderId()).isEqualTo(3);
    }

    @Test
    void partialFillReducesHeadQuantityAndTotalVolume() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        level.addOrder(1, 10, 100);
        level.addOrder(2, 20, 200);

        assertThat(level.updateHeadQuantity(4)).isEqualTo(1L);

        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        assertThat(level.peekHeadQuantity()).isEqualTo(4);
        assertThat(level.peekHeadClientId()).isEqualTo(100);
        assertThat(level.getOrderCount()).isEqualTo(2);
        assertThat(level.getTotalVolume()).isEqualTo(24);
    }

    @Test
    void fullFillDequeuesTheHeadAndExposesTheNextOrder() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        level.addOrder(1, 10, 100);
        level.addOrder(2, 20, 200);

        assertThat(level.updateHeadQuantity(0)).isEqualTo(1L);

        assertThat(level.getOrderCount()).isEqualTo(1);
        assertThat(level.getTotalVolume()).isEqualTo(20);
        assertThat(level.peekHeadOrderId()).isEqualTo(2);
        assertThat(level.peekHeadQuantity()).isEqualTo(20);
        assertThat(level.peekHeadClientId()).isEqualTo(200);
    }

    @Test
    void wrapsAroundWithoutLosingFifoOrder() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        for (long id = 1; id <= 300; id++) {
            assertThat(level.addOrder(id, id * 10, id + 1000)).isTrue();
        }
        for (int i = 0; i < 200; i++) {
            level.removeHead();
        }
        for (long id = 301; id <= 600; id++) {
            assertThat(level.addOrder(id, id * 10, id + 1000)).isTrue();
        }

        assertThat(level.getOrderCount()).isEqualTo(400);
        for (long expected = 201; expected <= 600; expected++) {
            assertThat(level.peekHeadOrderId()).isEqualTo(expected);
            assertThat(level.peekHeadQuantity()).isEqualTo(expected * 10);
            assertThat(level.peekHeadClientId()).isEqualTo(expected + 1000);
            level.removeHead();
        }
        assertThat(level.isEmpty()).isTrue();
    }

    @Test
    void rejectsAnOrderWhenTheLevelIsFull() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        for (long id = 1; id <= 512; id++) {
            assertThat(level.addOrder(id, 1, id + 1000)).isTrue();
        }

        assertThat(level.addOrder(513, 1, 1513)).isFalse();
        assertThat(level.getOrderCount()).isEqualTo(512);
        assertThat(level.peekHeadOrderId()).isEqualTo(1);

        level.removeHead();
        assertThat(level.addOrder(513, 1, 1513)).isTrue();
        assertThat(level.getOrderCount()).isEqualTo(512);
    }

    @Test
    void resetClearsTheLevelForReuse() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        level.addOrder(1, 10, 100);
        level.addOrder(2, 20, 200);

        level.reset(PRICE_TICKS + 1);

        assertThat(level.isEmpty()).isTrue();
        assertThat(level.getOrderCount()).isZero();
        assertThat(level.getTotalVolume()).isZero();
        assertThat(level.getPriceTicks()).isEqualTo(PRICE_TICKS + 1);

        assertThat(level.addOrder(3, 30, 300)).isTrue();
        assertThat(level.peekHeadOrderId()).isEqualTo(3);
        assertThat(level.peekHeadQuantity()).isEqualTo(30);
        assertThat(level.peekHeadClientId()).isEqualTo(300);
    }

    @Test
    void addOrderSlotExposesFieldsAndHeadPeeks() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);

        int first = level.addOrderSlot(1, 10, 100);
        int second = level.addOrderSlot(2, 20, 200);

        assertThat(first).isNotNegative();
        assertThat(second).isNotNegative().isNotEqualTo(first);
        assertThat(level.orderIdAt(first)).isEqualTo(1);
        assertThat(level.quantityAt(first)).isEqualTo(10);
        assertThat(level.clientIdAt(first)).isEqualTo(100);
        assertThat(level.orderIdAt(second)).isEqualTo(2);
        assertThat(level.quantityAt(second)).isEqualTo(20);
        assertThat(level.clientIdAt(second)).isEqualTo(200);
        assertThat(level.getOrderCount()).isEqualTo(2);
        assertThat(level.getTotalVolume()).isEqualTo(30);
        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        assertThat(level.peekHeadQuantity()).isEqualTo(10);
        assertThat(level.peekHeadClientId()).isEqualTo(100);
    }

    @Test
    void removeSlotRemovesArbitraryOrderPreservingFifoAndVolume() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        int first = level.addOrderSlot(1, 10, 100);
        int second = level.addOrderSlot(2, 20, 200);
        int third = level.addOrderSlot(3, 30, 300);

        assertThat(level.removeSlot(second)).isEqualTo(2);

        assertThat(level.getOrderCount()).isEqualTo(2);
        assertThat(level.getTotalVolume()).isEqualTo(40);
        assertThat(level.orderIdAt(first)).isEqualTo(1);
        assertThat(level.quantityAt(first)).isEqualTo(10);
        assertThat(level.clientIdAt(first)).isEqualTo(100);
        assertThat(level.orderIdAt(third)).isEqualTo(3);
        assertThat(level.quantityAt(third)).isEqualTo(30);
        assertThat(level.clientIdAt(third)).isEqualTo(300);
        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        level.removeHead();
        assertThat(level.peekHeadOrderId()).isEqualTo(3);
        assertThat(level.getTotalVolume()).isEqualTo(30);
        level.removeHead();
        assertThat(level.isEmpty()).isTrue();
        assertThat(level.getTotalVolume()).isZero();
    }

    @Test
    void updateQuantityUpdatesSlotAndVolumeWithoutChangingOrder() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        int first = level.addOrderSlot(1, 10, 100);
        int second = level.addOrderSlot(2, 20, 200);

        level.updateQuantity(second, 5);

        assertThat(level.quantityAt(second)).isEqualTo(5);
        assertThat(level.getTotalVolume()).isEqualTo(15);
        assertThat(level.getOrderCount()).isEqualTo(2);
        assertThat(level.peekHeadOrderId()).isEqualTo(1);

        level.updateQuantity(first, 4);

        assertThat(level.quantityAt(first)).isEqualTo(4);
        assertThat(level.peekHeadQuantity()).isEqualTo(4);
        assertThat(level.getTotalVolume()).isEqualTo(9);
        assertThat(level.orderIdAt(first)).isEqualTo(1);
        assertThat(level.clientIdAt(first)).isEqualTo(100);
    }

    @Test
    void moveToTailMovesHeadToEndOfFifoWithoutChangingVolume() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        int first = level.addOrderSlot(1, 10, 100);
        level.addOrderSlot(2, 20, 200);
        level.addOrderSlot(3, 30, 300);

        level.moveToTail(first);

        assertThat(level.getOrderCount()).isEqualTo(3);
        assertThat(level.getTotalVolume()).isEqualTo(60);
        assertThat(level.peekHeadOrderId()).isEqualTo(2);
        assertThat(level.peekHeadQuantity()).isEqualTo(20);
        assertThat(level.peekHeadClientId()).isEqualTo(200);
        level.removeHead();
        assertThat(level.peekHeadOrderId()).isEqualTo(3);
        level.removeHead();
        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        level.removeHead();
        assertThat(level.isEmpty()).isTrue();
        assertThat(level.getTotalVolume()).isZero();
    }

    @Test
    void removeHeadRemovesHeadAndFreesSlotForReuse() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        int first = level.addOrderSlot(1, 10, 100);
        level.addOrderSlot(2, 20, 200);

        level.removeHead();

        assertThat(level.getOrderCount()).isEqualTo(1);
        assertThat(level.getTotalVolume()).isEqualTo(20);
        assertThat(level.peekHeadOrderId()).isEqualTo(2);
        assertThat(level.peekHeadQuantity()).isEqualTo(20);
        assertThat(level.peekHeadClientId()).isEqualTo(200);

        int third = level.addOrderSlot(3, 30, 300);
        assertThat(third).isEqualTo(first);
        assertThat(level.orderIdAt(third)).isEqualTo(3);
        assertThat(level.quantityAt(third)).isEqualTo(30);
        assertThat(level.clientIdAt(third)).isEqualTo(300);
        assertThat(level.getOrderCount()).isEqualTo(2);
        assertThat(level.getTotalVolume()).isEqualTo(50);
    }

    @Test
    void fullFillFreesHeadSlotForReuse() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        int first = level.addOrderSlot(1, 10, 100);
        level.addOrderSlot(2, 20, 200);

        level.updateHeadQuantity(0);

        assertThat(level.getOrderCount()).isEqualTo(1);
        assertThat(level.getTotalVolume()).isEqualTo(20);
        assertThat(level.peekHeadOrderId()).isEqualTo(2);
        assertThat(level.addOrderSlot(3, 30, 300)).isEqualTo(first);
        assertThat(level.getOrderCount()).isEqualTo(2);
        assertThat(level.getTotalVolume()).isEqualTo(50);
        assertThat(level.peekHeadOrderId()).isEqualTo(2);
        level.removeHead();
        assertThat(level.peekHeadOrderId()).isEqualTo(3);
    }

    @Test
    void setPriceTicksUpdatesPriceWithoutClearingOrders() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        level.addOrder(1, 10, 100);

        level.setPriceTicks(PRICE_TICKS + 1);

        assertThat(level.getPriceTicks()).isEqualTo(PRICE_TICKS + 1);
        assertThat(level.getOrderCount()).isEqualTo(1);
        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        assertThat(level.peekHeadQuantity()).isEqualTo(10);
        assertThat(level.peekHeadClientId()).isEqualTo(100);
    }

    @Test
    void resetMakesAllSlotsReusableAgain() {
        var level = new PriceLevel();
        level.reset(PRICE_TICKS);
        for (long id = 1; id <= 512; id++) {
            assertThat(level.addOrderSlot(id, 1, id + 1000)).isNotNegative();
        }
        assertThat(level.addOrderSlot(513, 1, 1513)).isEqualTo(-1);

        level.reset(PRICE_TICKS + 1);

        assertThat(level.isEmpty()).isTrue();
        assertThat(level.getOrderCount()).isZero();
        assertThat(level.getTotalVolume()).isZero();
        for (long id = 1; id <= 512; id++) {
            assertThat(level.addOrderSlot(id, 1, id + 1000)).isNotNegative();
        }
        assertThat(level.getOrderCount()).isEqualTo(512);
        assertThat(level.getTotalVolume()).isEqualTo(512);
        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        assertThat(level.peekHeadQuantity()).isEqualTo(1);
        assertThat(level.peekHeadClientId()).isEqualTo(1001);
    }
}
