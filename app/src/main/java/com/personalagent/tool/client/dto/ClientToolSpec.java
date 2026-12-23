package com.personalagent.tool.client.dto;

import java.time.Duration;

import com.personalagent.model.dto.ToolDefinition;

/** CLI가 로컬에서 실행하는 도구 정의. 정의는 서버가 소유한다. */
public record ClientToolSpec(String name, String description, String inputSchema,
                             boolean dangerous, Duration timeout) {

    /** 모델에 전달하는 도구 정의. */
    public ToolDefinition definition() {
        return new ToolDefinition(name, description, inputSchema);
    }
}
