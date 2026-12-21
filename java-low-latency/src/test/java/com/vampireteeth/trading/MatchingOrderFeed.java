package com.vampireteeth.trading;

import java.util.Random;

/**
 * Deterministic synthetic mixed order feed used by the matching-engine benchmarks.
 *
 * <p>Roughly 40% NEW, 30% CANCEL, and 30% MODIFY. Cancel and modify events target order ids
 * issued by earlier NEW events in a recent window; half of the modifies keep the target's
 * resting price/side to exercise the in-place/tail branches and the rest exercise
 * cancel-and-rematch.
 */
final class MatchingOrderFeed {

    static final long DEFAULT_SEED = 42L;
    static final int CANCEL_PERCENT = 30;
    static final int MODIFY_PERCENT = 30;
    static final int ACTIVE_ORDER_WINDOW = 64;

    final int[] clientIds = {100, 200, 300, 400}; // power-of-two length
    final int[] sides = {Side.BUY, Side.SELL}; // power-of-two length
    final int[] symbols = {0, 1, 2, 3, 4, 5, 6, 7}; // power-of-two length
    final long[] minPriceTicksBySymbol = new long[symbols.length];

    final int[] clientIdIdxes;
    final int[] sideIdxes;
    final int[] symbolsIdxes;
    final int[] quantities;
    final long[] priceTicks;
    final long[] orderIds;
    final int[] actions;

    private final int size;

    MatchingOrderFeed(long seed, int size) {
        if (size <= 0) {
            throw new IllegalArgumentException("size must be positive: " + size);
        }
        this.size = size;
        this.clientIdIdxes = new int[size];
        this.sideIdxes = new int[size];
        this.symbolsIdxes = new int[size];
        this.quantities = new int[size];
        this.priceTicks = new long[size];
        this.orderIds = new long[size];
        this.actions = new int[size];

        double[] priceMeans = {200.00, 220.00, 195.00, 155.00, 160.00, 202.00, 220.00, 175.00};
        double[] stdDevs = {.20, .25, .30, .20, .15, .35, .20, .15};
        for (int s = 0; s < symbols.length; s++) {
            minPriceTicksBySymbol[s] = OrderBook.ticks(priceMeans[s] - 6 * stdDevs[s]);
        }

        var rand = new Random(seed);
        long[] openOrderIds = new long[size];
        int openCount = 0;
        for (int i = 0; i < size; i++) {
            int clientIdx = rand.nextInt() & (clientIds.length - 1);
            int sideIdx = rand.nextInt() & (sides.length - 1);
            int symbolIdx = rand.nextInt() & (symbols.length - 1);

            clientIdIdxes[i] = clientIdx;
            sideIdxes[i] = sideIdx;
            symbolsIdxes[i] = symbolIdx;
            priceTicks[i] = OrderBook.ticks(rand.nextGaussian(priceMeans[symbolIdx], stdDevs[symbolIdx]));
            quantities[i] = rand.nextInt(50, 200);

            int roll = rand.nextInt(100);
            int action;
            long orderId;
            if (openCount > 0 && roll < CANCEL_PERCENT) {
                action = OrderAction.CANCEL;
                int openIdx = pickOpenIndex(rand, openCount);
                orderId = openOrderIds[openIdx];
                openOrderIds[openIdx] = openOrderIds[--openCount];
            } else if (openCount > 0 && roll < CANCEL_PERCENT + MODIFY_PERCENT) {
                action = OrderAction.MODIFY;
                int openIdx = pickOpenIndex(rand, openCount);
                orderId = openOrderIds[openIdx];
                if ((rand.nextInt() & 1) == 0) {
                    int targetIdx = (int) orderId;
                    sideIdxes[i] = sideIdxes[targetIdx];
                    priceTicks[i] = priceTicks[targetIdx];
                    if (quantities[i] == quantities[targetIdx]) {
                        quantities[i] = quantities[i] == 199 ? 198 : quantities[i] + 1;
                    }
                }
            } else {
                action = OrderAction.NEW;
                orderId = i;
                openOrderIds[openCount++] = orderId;
            }
            actions[i] = action;
            orderIds[i] = orderId;
        }
    }

    private static int pickOpenIndex(Random rand, int openCount) {
        int windowStart = Math.max(0, openCount - ACTIVE_ORDER_WINDOW);
        return windowStart + rand.nextInt(openCount - windowStart);
    }

    int size() {
        return size;
    }
}
