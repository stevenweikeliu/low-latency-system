package com.vampireteeth.trading;


import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static com.vampireteeth.trading.BitSet3LevelIndexPriceBook.L0_IDX_LIMIT;
import static com.vampireteeth.trading.BitSet3LevelIndexPriceBook.L1_IDX_LIMIT;
import static org.assertj.core.api.Assertions.assertThat;

class BitSet3LevelIndexPriceBookTest {

    private BitSet3LevelIndexPriceBook priceBook;

    @BeforeEach
    void setUp() {
        this.priceBook = new BitSet3LevelIndexPriceBook();
    }

    private void assertBitsAreSetForAllLevels(long l2, int bitL2, long[] l1, int bitL1, long[] l0, int bitL0) {
        assertThat(l2 & (1L<<bitL2)).isGreaterThan(0);
        assertThat(l1[bitL2] & (1L<<bitL1)).isGreaterThan(0);
        assertThat(l0[bitL2*64+bitL1] & (1L<<bitL0)).isGreaterThan(0);
    }

    private void assertBitsAreUnsetForAllLevels(long l2, int bitL2, long[] l1, int bitL1, long[] l0, int bitL0) {
        assertThat(l2 & (1L<<bitL2)).isEqualTo(0);
        assertThat(l1[bitL2] & (1L<<bitL1)).isEqualTo(0);
        assertThat(l0[bitL2*64+bitL1] & (1L<<bitL0)).isEqualTo(0);
    }

    @Test
    void shouldInsertBidsAtTheCorrectBits() {
        var priceIndex = 5 * L0_IDX_LIMIT + 12 * L1_IDX_LIMIT + 35;
        this.priceBook.insertBid(priceIndex);
        assertBitsAreSetForAllLevels(
                priceBook.bidsL2(), 5,
                priceBook.bidsL1(), 12,
                priceBook.bidsL0(), 35
        );
        assertThat(this.priceBook.bestBid()).isEqualTo(priceIndex);
    }

    @Test
    void shouldInsertAsksAtTheCorrectBits() {
        var priceIndex = 5 * L0_IDX_LIMIT + 12 * L1_IDX_LIMIT + 35;
        this.priceBook.insertAsk(priceIndex);
        assertBitsAreSetForAllLevels(
                priceBook.asksL2(), 5,
                priceBook.asksL1(), 12,
                priceBook.asksL0(), 35
        );
        assertThat(this.priceBook.bestAsk()).isEqualTo(priceIndex);
    }

    @Test
    void shouldReturnZeroAsTheBestBidWhenItIsTheOnlySetBit() {
        this.priceBook.insertBid(0);

        assertThat(this.priceBook.bestBid()).isZero();
    }

    @Test
    void shouldReturnZeroAsTheBestAskWhenItIsTheOnlySetBit() {
        this.priceBook.insertAsk(0);

        assertThat(this.priceBook.bestAsk()).isZero();
    }

    @Test
    void shouldGetBestBidsCorrectly() {
        var priceIndex1 = 5 * L0_IDX_LIMIT + 9 * L1_IDX_LIMIT + 24;
        var priceIndex2 = 3 * L0_IDX_LIMIT + 12 * L1_IDX_LIMIT + 35;
        assertThat(this.priceBook.bestBid()).isEqualTo(Integer.MIN_VALUE);
        this.priceBook.insertBid(priceIndex1);
        this.priceBook.insertBid(priceIndex2);
        assertThat(this.priceBook.bestBid()).isEqualTo(priceIndex1);
    }

    @Test
    void shouldGetBestAsksCorrectly() {
        var priceIndex1 = 5 * L0_IDX_LIMIT + 9 * L1_IDX_LIMIT + 24;
        var priceIndex2 = 3 * L0_IDX_LIMIT + 12 * L1_IDX_LIMIT + 35;
        assertThat(this.priceBook.bestAsk()).isEqualTo(Integer.MAX_VALUE);
        this.priceBook.insertAsk(priceIndex1);
        this.priceBook.insertAsk(priceIndex2);
        assertThat(this.priceBook.bestAsk()).isEqualTo(priceIndex2);
    }

    @Test
    void shouldRemoveBidsCorrectly() {
        var priceIndex1 = 5 * L0_IDX_LIMIT + 9 * L1_IDX_LIMIT + 24;
        var priceIndex2 = 3 * L0_IDX_LIMIT + 12 * L1_IDX_LIMIT + 35;
        this.priceBook.insertBid(priceIndex1);
        this.priceBook.insertBid(priceIndex2);
        this.priceBook.removeBid(priceIndex1);
        assertBitsAreUnsetForAllLevels(
                priceBook.bidsL2(), 5,
                priceBook.bidsL1(), 9,
                priceBook.bidsL0(),24
        );
        assertThat(this.priceBook.bestBid()).isEqualTo(priceIndex2);
        this.priceBook.removeBid(priceIndex2);
        assertBitsAreUnsetForAllLevels(
                priceBook.bidsL2(), 3,
                priceBook.bidsL1(), 12,
                priceBook.bidsL0(), 35
        );
        assertThat(this.priceBook.bestBid()).isEqualTo(Integer.MIN_VALUE);
    }

    @Test
    void shouldRemoveAsksCorrectly() {
        var priceIndex1 = 5 * L0_IDX_LIMIT + 9 * L1_IDX_LIMIT + 24;
        var priceIndex2 = 3 * L0_IDX_LIMIT + 12 * L1_IDX_LIMIT + 35;
        this.priceBook.insertAsk(priceIndex1);
        this.priceBook.insertAsk(priceIndex2);
        this.priceBook.removeAsk(priceIndex1);
        assertBitsAreUnsetForAllLevels(
                priceBook.asksL2(), 5,
                priceBook.asksL1(), 9,
                priceBook.asksL0(),24
        );
        assertThat(this.priceBook.bestAsk()).isEqualTo(priceIndex2);
        this.priceBook.removeAsk(priceIndex2);
        assertBitsAreUnsetForAllLevels(
                priceBook.asksL2(), 3,
                priceBook.asksL1(), 12,
                priceBook.asksL0(), 35
        );
        assertThat(this.priceBook.bestAsk()).isEqualTo(Integer.MAX_VALUE);
    }
}