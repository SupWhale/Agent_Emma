package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 서버 → 작업 호스트 {@code tool.check}: 위험 도구를 실행하지 않고 미리 확인해 달라는 요청 (요청자 승인 전).
 * 호스트는 {@code tool.check_result}로 결과(diff·경고·읽기 전용 여부) 또는 오류를 돌려준다.
 */
public record ToolCheckMessage(
        @JsonProperty("check_id") String checkId,
        @JsonProperty("tool_name") String toolName,
        @JsonProperty("arguments") String arguments) {

    @JsonProperty("type")
    public String type() {
        return "tool.check";
    }
}
