package com.vampireteeth.trading;

public class RunningTrackerWithVolatile implements RunningTracker {
    private volatile boolean running;

    @Override
    public void setRunning(boolean isRunning) {
        this.running = isRunning;
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
