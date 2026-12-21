package com.vampireteeth.trading;

public class Main {

    public static void main() throws Exception {

        MatchingEngine engine = new MatchingEngine(1024,
                (event, seq, eob) -> {
                    for (int i = 0; i < event.resultCount(); i++) {
                        System.out.println("[order result] " + event.resultType(i));
                    }
                })
                .setUpOrderBook(0, OrderBook.ticks(190.00))
                ;

        engine.start();
        try {
            System.out.println("=== Publishing test orders ===\n");

            // 1. Rest a SELL on the ask side
            engine.publishOrder(1, 100, 0, OrderBook.ticks(200.02), 100, Side.SELL, OrderAction.NEW);  // SELL 100 @ 200.02
            Thread.sleep(50);

            // 2. Rest another SELL at a better price
            engine.publishOrder(2, 200, 0, OrderBook.ticks(200.01), 60, Side.SELL, OrderAction.NEW);   // SELL 60 @ 200.01
            Thread.sleep(50);

            // 3. Rest a BUY on the bid side
            engine.publishOrder(3, 300, 0, OrderBook.ticks(199.98), 100, Side.BUY, OrderAction.NEW);  // BUY 100 @ 199.98
            Thread.sleep(50);

            // 4. Aggressive BUY that crosses the ask side
            engine.publishOrder(4, 400, 0, OrderBook.ticks(200.02), 130, Side.BUY, OrderAction.NEW);  // BUY 130 @ 200.02
            Thread.sleep(200);

            System.out.println("\n=== Final book state ===");
            System.out.println(engine.getBook(0));

            System.out.println("\nDone. Press Enter to exit.");
            System.in.read();
        } finally {
            engine.shutDown();
        }
        System.exit(0);
    }
}