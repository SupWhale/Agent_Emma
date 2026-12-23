package com.personalagent.model;

import java.util.List;

import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.model.exception.ModelOutputLimitException;
import com.personalagent.model.exception.ModelTimeoutException;
import com.personalagent.model.exception.ModelUnavailableException;

/**
 * 모델 호출 전략. 연결 실패·5xx는 {@link ModelUnavailableException}, 시간 초과는 {@link ModelTimeoutException},
 * 출력 한도 초과는 {@link ModelOutputLimitException}, 그 외 오류는 {@code AgentException(INTERNAL_ERROR)}로 변환한다.
 */
public interface ModelStrategy {

    /** 모델 이름 ({@code agent.models[].name}). */
    String name();

    /** 시스템 프롬프트, 이력, 도구 정의로 모델을 1회 호출한다. */
    ModelReply call(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools);

    /** 진행 알림을 받으며 1회 호출한다. 기본 구현(비스트리밍)은 알림을 보내지 않는다. */
    default ModelReply call(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools,
                            ModelCallListener listener) {
        return call(systemPrompt, history, tools);
    }

    /**
     * 생각(reasoning) 없이 도구와 함께 1회 호출한다 (MCP run_task의 thinking: false, 지시가 구체적인 작업).
     * 출력 한도는 평소와 같고, llama-server에 chat_template_kwargs.enable_thinking=false를 보낸다.
     */
    ModelReply callWithoutThinking(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools,
                                   ModelCallListener listener);
}
