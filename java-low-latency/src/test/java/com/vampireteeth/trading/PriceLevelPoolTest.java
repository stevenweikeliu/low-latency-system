package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PriceLevelPoolTest {

    @Test
    void preallocatesCapacityLevelsAndReportsExhaustion() {
        var pool = new PriceLevelPool(3);

        assertThat(pool.capacity()).isEqualTo(3);
        assertThat(pool.acquire()).isEqualTo(0);
        assertThat(pool.acquire()).isEqualTo(1);
        assertThat(pool.acquire()).isEqualTo(2);
        assertThat(pool.acquire()).isEqualTo(-1);
        assertThat(pool.get(0)).isSameAs(pool.get(0));
    }

    @Test
    void releaseResetsLevelAndReturnsIndexForReuse() {
        var pool = new PriceLevelPool(2);
        int first = pool.acquire();
        int second = pool.acquire();
        PriceLevel level = pool.get(first);
        level.reset(2_000_000L);
        level.addOrder(1L, 10L, 100L);

        pool.release(first);

        assertThat(level.getPriceTicks()).isZero();
        assertThat(level.isEmpty()).isTrue();
        assertThat(pool.acquire()).isEqualTo(first);
        assertThat(pool.acquire()).isEqualTo(-1);
        assertThat(pool.get(second)).isSameAs(pool.get(second));
    }

    @Test
    void interleavedReleaseReusesEachFreeIndexOnce() {
        var pool = new PriceLevelPool(3);
        int first = pool.acquire();
        int second = pool.acquire();
        int third = pool.acquire();

        pool.release(second);
        pool.release(first);

        assertThat(pool.acquire()).isEqualTo(second);
        assertThat(pool.acquire()).isEqualTo(first);
        assertThat(pool.acquire()).isEqualTo(-1);
        assertThat(pool.get(third)).isNotNull();
    }

    @Test
    void rejectsNonPositiveCapacityWithStacklessException() {
        assertThatThrownBy(() -> new PriceLevelPool(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("PriceLevelPool capacity must be positive")
                .satisfies(e -> assertThat(e.getStackTrace()).isEmpty());
        assertThatThrownBy(() -> new PriceLevelPool(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
