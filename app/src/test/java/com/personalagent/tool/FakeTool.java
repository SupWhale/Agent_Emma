package com.personalagent.tool;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import tools.jackson.databind.JsonNode;

import com.personalagent.tool.dto.ToolContext;

/** 결과·지연·예외를 지정할 수 있는 테스트용 도구. 호출 인자와 인터럽트 여부를 기록한다. */
public class FakeTool implements AgentTool {

    /** 도구 동작. */
    @FunctionalInterface
    public interface Behavior {
        String run(JsonNode args) throws Exception;
    }

    private final String name;
    private final boolean dangerous;
    private volatile Duration timeout;
    private volatile Behavior behavior;
    private final List<JsonNode> calls = new CopyOnWriteArrayList<>();
    private volatile boolean interrupted;
    private volatile CountDownLatch finished = new CountDownLatch(1);

    public FakeTool(String name, boolean dangerous) {
        this.name = name;
        this.dangerous = dangerous;
        reset();
    }

    /** 기본 동작(인자 그대로 반환)과 기록 초기화. */
    public void reset() {
        this.timeout = Duration.ofSeconds(5);
        this.behavior = args -> "ok:" + args;
        this.calls.clear();
        this.interrupted = false;
        this.finished = new CountDownLatch(1);
    }

    public FakeTool behavior(Behavior behavior) {
        this.behavior = behavior;
        return this;
    }

    public FakeTool timeout(Duration timeout) {
        this.timeout = timeout;
        return this;
    }

    /** 지정 시간 동안 대기하는 동작. 인터럽트되면 기록한다. */
    public FakeTool sleeping(Duration d) {
        return behavior(args -> {
            Thread.sleep(d);
            return "slept";
        });
    }

    public List<JsonNode> calls() {
        return List.copyOf(calls);
    }

    public boolean wasInterrupted() {
        return interrupted;
    }

    /** 실행 스레드가 끝날 때까지 대기. */
    public boolean awaitFinished(long millis) throws InterruptedException {
        return finished.await(millis, TimeUnit.MILLISECONDS);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String description() {
        return "테스트용 도구 " + name;
    }

    @Override
    public String inputSchema() {
        return "{\"type\":\"object\",\"properties\":{}}";
    }

    @Override
    public boolean dangerous() {
        return dangerous;
    }

    @Override
    public Duration timeout() {
        return timeout;
    }

    @Override
    public String execute(JsonNode args, ToolContext ctx) throws Exception {
        calls.add(args);
        try {
            return behavior.run(args);
        } catch (InterruptedException e) {
            interrupted = true;
            throw e;
        } finally {
            finished.countDown();
        }
    }
}
