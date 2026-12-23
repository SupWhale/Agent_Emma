package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 요청 처리 중 실제로 실행된 변경 작업 1건 (chat.reply의 changes). target은 경로·명령 등 표시용 요약. */
public record ToolChange(@JsonProperty("name") String name, @JsonProperty("target") String target) {
}
