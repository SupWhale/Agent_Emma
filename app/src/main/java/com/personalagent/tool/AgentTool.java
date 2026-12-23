package com.personalagent.tool;

import java.time.Duration;

import tools.jackson.databind.JsonNode;

import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.dto.ToolPreview;
import com.personalagent.tool.exception.ToolFailureException;

/** 모델이 호출할 수 있는 도구. 구현체는 Spring 빈으로 등록한다. */
public interface AgentTool {

    /** 도구 이름 (모델에 노출). */
    String name();

    /** 도구 설명 (모델에 노출). */
    String description();

    /** 인자 JSON Schema 문자열. */
    String inputSchema();

    /** true면 실행 전 사용자 승인이 필요하다. */
    boolean dangerous();

    /** 실행 제한 시간. */
    Duration timeout();

    /**
     * 실행하지 않고 미리 확인한다 (MCP 승인 요청 전). 실행해도 실패할 인자면 {@link ToolFailureException}을 던져
     * 승인을 묻지 않고 모델에 돌려준다. 미리 보여 줄 것이 없으면 빈 값.
     */
    default java.util.Optional<ToolPreview> preview(JsonNode args, ToolContext ctx) throws Exception {
        return java.util.Optional.empty();
    }

    /**
     * 도구 실행. 의도된 실패는 {@link ToolFailureException}을 던진다.
     * 인터럽트되면 가능한 빨리 중단해야 한다.
     */
    String execute(JsonNode args, ToolContext ctx) throws Exception;
}
