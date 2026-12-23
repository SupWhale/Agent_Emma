package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 서버 → 클라이언트 {@code tool.execute}. arguments는 모델이 생성한 원본 문자열.
 * pre_approved는 위험 도구를 서버가 이미 승인받았을 때(작업 호스트의 caller 승인)만 true로 넣는다.
 */
public record ToolExecuteMessage(
        @JsonProperty("execution_id") String executionId,
        @JsonProperty("tool_name") String toolName,
        @JsonProperty("arguments") String arguments,
        @JsonProperty("dangerous") boolean dangerous,
        @JsonProperty("timeout_sec") long timeoutSec,
        @JsonInclude(JsonInclude.Include.NON_NULL) @JsonProperty("pre_approved") Boolean preApproved) {

    @JsonProperty("type")
    public String type() {
        return "tool.execute";
    }
}
