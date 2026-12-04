package com.vampireteeth.trading;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

public class RunningTrackerWithVarHandle implements RunningTracker {
    protected long p1,p2,p3,p4,p5,p6,p7; // 56-bytes padding
    private long running = 0L;
    protected long p11,p12,p13,p14,p15,p16,p17; // 56-bytes padding

    private static final VarHandle RUNNING;

    static {
        var lookup = MethodHandles.lookup();
        try {
            RUNNING = lookup.findVarHandle(RunningTrackerWithVarHandle.class, "running", long.class);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @Override
    public void setRunning(boolean isRunning) {
        RUNNING.setRelease(this, isRunning ? 1L : 0L);
    }

    @Override
    public boolean isRunning() {
        return ((long)RUNNING.getAcquire(this)) > 0L;
    }
}
