package com.personalagent.model.dto;

import java.util.List;

import com.personalagent.model.support.ToolCallMarkup;

/**
 * 모델 응답 1건. toolCalls가 비어 있으면 텍스트 응답.
 *
 * @param droppedToolMarkup 모델 서버가 도구 호출로 해석하지 못한 도구 호출 문법을 텍스트에서 지웠는지
 *                          ({@link ToolCallMarkup}). 지운 도구 호출은 실행되지 않는다
 */
public record ModelReply(String text, List<ToolCallRequest> toolCalls, boolean droppedToolMarkup) {

    public ModelReply {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    public ModelReply(String text, List<ToolCallRequest> toolCalls) {
        this(text, toolCalls, false);
    }

    /** 도구 호출 포함 여부. */
    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }

    /** 텍스트 응답. */
    public static ModelReply text(String text) {
        return new ModelReply(text, List.of());
    }

    /** 도구 호출 응답. */
    public static ModelReply toolCalls(ToolCallRequest... calls) {
        return new ModelReply(null, List.of(calls));
    }
}
