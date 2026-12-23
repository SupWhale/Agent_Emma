package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 서버 → 클라이언트 {@code tool.cancel}. */
public record ToolCancelMessage(@JsonProperty("execution_id") String executionId) {

    @JsonProperty("type")
    public String type() {
        return "tool.cancel";
    }
}
