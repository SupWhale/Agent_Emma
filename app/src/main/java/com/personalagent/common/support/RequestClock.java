package com.personalagent.common.support;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * 제한 시간 하나의 시계 (docs/design/approval-safety-design.md 5장). 멈춘 동안에는 남은 시간이 줄지 않는다.
 * pause·resume은 겹쳐 불러도 되며(깊이), 짝이 맞지 않는 resume은 무시한다.
 */
public final class RequestClock {

    private final long budgetNanos;
    private final LongSupplier nanoTime;
    private final long startNanos;
    private long pausedNanos;
    private long pauseStartNanos;
    private int depth;

    public RequestClock(Duration budget) {
        this(budget, System::nanoTime);
    }

    RequestClock(Duration budget, LongSupplier nanoTime) {
        this.budgetNanos = budget.toNanos();
        this.nanoTime = nanoTime;
        this.startNanos = nanoTime.getAsLong();
    }

    public synchronized void pause() {
        if (depth++ == 0) {
            pauseStartNanos = nanoTime.getAsLong();
        }
    }

    public synchronized void resume() {
        if (depth == 0) {
            return;
        }
        if (--depth == 0) {
            pausedNanos += nanoTime.getAsLong() - pauseStartNanos;
        }
    }

    public synchronized boolean isPaused() {
        return depth > 0;
    }

    /** 남은 시간 (밀리초, 다 썼으면 0 이하). */
    public synchronized long remainingMillis() {
        long now = nanoTime.getAsLong();
        long paused = pausedNanos + (depth > 0 ? now - pauseStartNanos : 0);
        return (budgetNanos - (now - startNanos - paused)) / 1_000_000;
    }
}
