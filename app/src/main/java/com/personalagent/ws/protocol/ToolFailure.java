package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 요청 처리 중 실행되지 않았거나 실패한 도구 1건 (chat.reply의 tool_errors). */
public record ToolFailure(@JsonProperty("name") String name, @JsonProperty("error") String error) {
}
