package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 서버 → 클라이언트 {@code tool.activity}. cli 세션에서 서버 도구가 실행될 때 표시용으로 보낸다. */
public record ToolActivityMessage(
        @JsonProperty("tool_name") String toolName,
        @JsonProperty("arguments") String arguments) {

    @JsonProperty("location")
    public String location() {
        return "server";
    }

    @JsonProperty("type")
    public String type() {
        return "tool.activity";
    }
}
