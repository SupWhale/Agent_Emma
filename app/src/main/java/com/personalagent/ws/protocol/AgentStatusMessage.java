package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 서버 → 클라이언트 {@code agent.status}. */
public record AgentStatusMessage(
        @JsonProperty("state") String state,
        @JsonProperty("detail") String detail) {

    @JsonProperty("type")
    public String type() {
        return "agent.status";
    }
}
