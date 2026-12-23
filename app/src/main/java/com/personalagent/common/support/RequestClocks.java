package com.personalagent.common.support;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;

/**
 * 세션별 제한 시간 시계 (docs/design/approval-safety-design.md 5장). 요청·MCP 작업·worker의 제한 시간을 시계로 재고,
 * 승인을 기다리는 동안에는 그 세션의 시계를 모두(요청과 그 안의 worker) 멈춘다.
 */
@Component
public class RequestClocks {

    /** 멈춰 있는 동안 결과를 다시 확인하는 간격. */
    static final long POLL_MILLIS = 1000;

    private final Map<String, List<RequestClock>> clocks = new ConcurrentHashMap<>();

    /**
     * 제한 시간 budget 안에서 future의 결과를 기다린다. 승인을 기다린 시간은 세지 않는다.
     *
     * @throws TimeoutException 멈추지 않은 시간이 budget을 넘음 (future는 취소하지 않는다)
     */
    public <T> T await(String sessionId, Duration budget, Future<T> future)
            throws InterruptedException, ExecutionException, TimeoutException {
        RequestClock clock = new RequestClock(budget);
        clocks.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(clock);
        try {
            while (true) {
                long remaining = clock.remainingMillis();
                if (!clock.isPaused() && remaining <= 0) {
                    throw new TimeoutException();
                }
                long wait = clock.isPaused() ? POLL_MILLIS : Math.min(remaining, POLL_MILLIS);
                try {
                    return future.get(Math.max(1, wait), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    // 남은 시간을 다시 계산한다 (그 사이 멈췄거나 풀렸을 수 있음)
                }
            }
        } finally {
            clocks.computeIfPresent(sessionId, (k, list) -> {
                list.remove(clock);
                return list.isEmpty() ? null : list;
            });
        }
    }

    /** 이 세션의 시계를 모두 멈춘다. */
    public void pause(String sessionId) {
        clocks.getOrDefault(sessionId, List.of()).forEach(RequestClock::pause);
    }

    /** 이 세션의 시계를 다시 움직인다. */
    public void resume(String sessionId) {
        clocks.getOrDefault(sessionId, List.of()).forEach(RequestClock::resume);
    }

    /** 이 세션의 시계를 멈춘 채 실행한다 (승인 대기). */
    public <T> T paused(String sessionId, Supplier<T> action) {
        List<RequestClock> current = List.copyOf(clocks.getOrDefault(sessionId, List.of()));
        current.forEach(RequestClock::pause);
        try {
            return action.get();
        } finally {
            current.forEach(RequestClock::resume);
        }
    }

    /** 이 세션에 멈춘 시계가 있는지 (확인·테스트용). */
    public boolean isPaused(String sessionId) {
        return clocks.getOrDefault(sessionId, List.of()).stream().anyMatch(RequestClock::isPaused);
    }
}
