package com.personalagent.ws.protocol;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 서버 → 클라이언트 {@code host.registered}: 작업 호스트 등록 완료. features: 서버가 지원하는 선택 기능. */
public record HostRegisteredMessage(
        @JsonProperty("name") String name,
        @JsonProperty("tools") List<String> tools,
        @JsonProperty("approval") String approval,
        @JsonProperty("limits") SessionStartedMessage.Limits limits,
        @JsonProperty("features") List<String> features) {

    @JsonProperty("type")
    public String type() {
        return "host.registered";
    }
}
