package com.personalagent.orchestrator.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;

import org.springframework.stereotype.Component;

/**
 * 세션별 실행 중인 요청 (메모리). 같은 세션의 동시 요청을 막고, 요청 취소와
 * 실행 중에 끼워 넣은 메시지(chat.steer, loop-control-design.md 6장)를 다룬다.
 */
@Component
public class RunningSessions {

    private static final class Entry {
        volatile Future<?> future;
        volatile boolean cancelled;
        final Queue<String> steers = new ConcurrentLinkedQueue<>();
    }

    private final Map<String, Entry> running = new ConcurrentHashMap<>();

    /** 실행 시작. 이미 실행 중이면 false. */
    public boolean tryStart(String sessionId) {
        return running.putIfAbsent(sessionId, new Entry()) == null;
    }

    /** 실행 중인 요청의 Future 등록. 그 전에 취소가 요청됐으면 즉시 취소한다. */
    public void attach(String sessionId, Future<?> future) {
        Entry e = running.get(sessionId);
        if (e == null) {
            return;
        }
        e.future = future;
        if (e.cancelled) {
            future.cancel(true);
        }
    }

    /** 실행 중인 요청 취소. 실행 중이 아니면 false. */
    public boolean cancel(String sessionId) {
        Entry e = running.get(sessionId);
        if (e == null) {
            return false;
        }
        e.cancelled = true;
        Future<?> f = e.future;
        if (f != null) {
            f.cancel(true);
        }
        return true;
    }

    /** 취소가 요청된 요청인지 여부. */
    public boolean isCancelled(String sessionId) {
        Entry e = running.get(sessionId);
        return e != null && e.cancelled;
    }

    /** 실행 중인 요청에 메시지를 끼워 넣는다. 실행 중이 아니면 false. */
    public boolean steer(String sessionId, String text) {
        Entry e = running.get(sessionId);
        if (e == null) {
            return false;
        }
        e.steers.add(text);
        return true;
    }

    /** 끼워 넣은 메시지를 넣은 순서대로 꺼낸다. */
    public List<String> takeSteers(String sessionId) {
        Entry e = running.get(sessionId);
        List<String> taken = new ArrayList<>();
        if (e != null) {
            for (String s; (s = e.steers.poll()) != null; ) {
                taken.add(s);
            }
        }
        return taken;
    }

    /** 실행 종료. 반영하지 못하고 남은 끼워 넣은 메시지를 돌려준다. */
    public List<String> finish(String sessionId) {
        Entry e = running.remove(sessionId);
        return e == null ? List.of() : List.copyOf(e.steers);
    }

    /** 실행 중 여부. */
    public boolean isRunning(String sessionId) {
        return running.containsKey(sessionId);
    }
}
