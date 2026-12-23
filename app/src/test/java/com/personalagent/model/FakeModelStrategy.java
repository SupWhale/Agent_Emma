package com.personalagent.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.ToolDefinition;

/** 미리 정한 응답을 순서대로 반환하고, 받은 입력(history, tools)을 기록하는 테스트용 모델. */
public class FakeModelStrategy implements ModelStrategy {

    /**
     * 1회 호출 입력 기록. history는 호출 시점의 복사본.
     * thinking은 생각을 켜고 불렀는지 (도구와 함께 생각 없이 부르면 false).
     */
    public record Invocation(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools,
                             boolean thinking) {}

    private final String name;
    private final List<Supplier<ModelReply>> replies = Collections.synchronizedList(new ArrayList<>());
    private final List<Invocation> invocations = Collections.synchronizedList(new ArrayList<>());
    private volatile Supplier<ModelReply> fallback;
    private volatile boolean streaming;

    public FakeModelStrategy(String name) {
        this.name = name;
    }

    /** 응답 추가. */
    public FakeModelStrategy reply(ModelReply reply) {
        replies.add(() -> reply);
        return this;
    }

    /** 동작 지정 응답 추가 (지연·예외 등). */
    public FakeModelStrategy reply(Supplier<ModelReply> supplier) {
        replies.add(supplier);
        return this;
    }

    /** 준비된 응답이 모두 소진된 뒤 반복해서 사용할 응답. */
    public FakeModelStrategy otherwise(Supplier<ModelReply> supplier) {
        this.fallback = supplier;
        return this;
    }

    /** true면 스트리밍 어댑터처럼 진행(PROMPT → TEXT → DONE)과 답변 조각(2글자씩)을 리스너에 알린다. */
    public FakeModelStrategy streaming(boolean streaming) {
        this.streaming = streaming;
        return this;
    }

    /** 준비된 응답과 기록 초기화. */
    public void reset() {
        replies.clear();
        invocations.clear();
        fallback = null;
        streaming = false;
    }

    public List<Invocation> invocations() {
        return List.copyOf(invocations);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public ModelReply call(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools,
                           ModelCallListener listener) {
        return respond(new Invocation(systemPrompt, List.copyOf(history), List.copyOf(tools), true), listener);
    }

    @Override
    public ModelReply callWithoutThinking(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools,
                                          ModelCallListener listener) {
        return respond(new Invocation(systemPrompt, List.copyOf(history), List.copyOf(tools), false), listener);
    }

    /** 스트리밍이면 진행·답변 조각을 리스너에 알린다. */
    private ModelReply respond(Invocation invocation, ModelCallListener listener) {
        if (!streaming) {
            return next(invocation);
        }
        listener.onProgress(ModelProgress.of(ModelProgress.Phase.PROMPT));
        ModelReply reply = next(invocation);
        String text = reply.text() == null ? "" : reply.text();
        for (int i = 0; i < text.length(); i += 2) {
            listener.onText(text.substring(i, Math.min(text.length(), i + 2)));
            listener.onProgress(new ModelProgress(ModelProgress.Phase.TEXT, null, Math.min(text.length(), i + 2)));
        }
        listener.onProgress(new ModelProgress(ModelProgress.Phase.DONE, null, text.length()));
        return reply;
    }

    @Override
    public ModelReply call(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools) {
        return next(new Invocation(systemPrompt, List.copyOf(history), List.copyOf(tools), true));
    }

    private ModelReply next(Invocation invocation) {
        invocations.add(invocation);
        Supplier<ModelReply> next;
        synchronized (replies) {
            next = replies.isEmpty() ? fallback : replies.removeFirst();
        }
        if (next == null) {
            throw new IllegalStateException("FakeModelStrategy: 준비된 응답이 없습니다");
        }
        return next.get();
    }
}
