package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MatchingOrderFeedTest {

    @Test
    void sameSeedProducesIdenticalFeed() {
        var first = new MatchingOrderFeed(42L, 1_000);
        var second = new MatchingOrderFeed(42L, 1_000);

        assertThat(first.size()).isEqualTo(1_000);
        assertThat(second.actions).containsExactly(first.actions);
        assertThat(second.orderIds).containsExactly(first.orderIds);
        assertThat(second.priceTicks).containsExactly(first.priceTicks);
        assertThat(second.quantities).containsExactly(first.quantities);
        assertThat(second.sideIdxes).containsExactly(first.sideIdxes);
        assertThat(second.symbolsIdxes).containsExactly(first.symbolsIdxes);
    }

    @Test
    void differentSeedsProduceDifferentFeeds() {
        var first = new MatchingOrderFeed(1L, 1_000);
        var second = new MatchingOrderFeed(2L, 1_000);

        assertThat(first.priceTicks).isNotEqualTo(second.priceTicks);
    }

    @Test
    void feedUsesA40New30Cancel30ModifyMix() {
        var feed = new MatchingOrderFeed(42L, 10_000);

        int newCount = 0;
        int cancelCount = 0;
        int modifyCount = 0;
        for (int action : feed.actions) {
            switch (action) {
                case OrderAction.NEW -> newCount++;
                case OrderAction.CANCEL -> cancelCount++;
                case OrderAction.MODIFY -> modifyCount++;
                default -> throw new AssertionError("Unexpected action " + action);
            }
        }

        // Roughly 40% NEW, 30% CANCEL, 30% MODIFY over 10k events.
        assertThat(newCount).isBetween(3_800, 4_200);
        assertThat(cancelCount).isBetween(2_850, 3_150);
        assertThat(modifyCount).isBetween(2_850, 3_150);
    }

    @Test
    void cancelAndModifyEventsTargetPreviouslyIssuedNewOrderIds() {
        var feed = new MatchingOrderFeed(42L, 10_000);
        Set<Long> issued = new HashSet<>();

        for (int i = 0; i < feed.size(); i++) {
            int action = feed.actions[i];
            long orderId = feed.orderIds[i];
            if (action == OrderAction.NEW) {
                assertThat(issued.add(orderId)).isTrue();
            } else if (action == OrderAction.CANCEL || action == OrderAction.MODIFY) {
                assertThat(issued).contains(orderId);
            }
        }
    }
}
