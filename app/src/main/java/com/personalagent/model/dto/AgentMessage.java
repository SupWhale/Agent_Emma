package com.personalagent.model.dto;

import java.util.List;

/**
 * 대화 메시지 1건. 에이전트 루프와 저장 계층은 Spring AI 타입 대신 이 타입을 사용한다.
 *
 * @param role       메시지 역할
 * @param text       USER, ASSISTANT, NOTICE 텍스트 (ASSISTANT는 null 가능)
 * @param toolCalls  ASSISTANT 전용, 없으면 빈 목록
 * @param toolCallId TOOL 전용
 * @param toolName   TOOL 전용
 * @param result     TOOL 전용: 도구 결과 또는 ToolErrors JSON
 */
public record AgentMessage(
        Role role,
        String text,
        List<ToolCallRequest> toolCalls,
        String toolCallId,
        String toolName,
        String result) {

    public AgentMessage {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    /** 사용자 메시지. */
    public static AgentMessage user(String text) {
        return new AgentMessage(Role.USER, text, List.of(), null, null, null);
    }

    /** 모델 응답 메시지. */
    public static AgentMessage assistant(String text, List<ToolCallRequest> toolCalls) {
        return new AgentMessage(Role.ASSISTANT, text, toolCalls, null, null, null);
    }

    /** 도구 결과 메시지. */
    public static AgentMessage tool(String toolCallId, String toolName, String result) {
        return new AgentMessage(Role.TOOL, null, List.of(), toolCallId, toolName, result);
    }

    /** 알림 메시지 (모델에는 보내지 않음). */
    public static AgentMessage notice(String text) {
        return new AgentMessage(Role.NOTICE, text, List.of(), null, null, null);
    }
}
