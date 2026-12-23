package com.personalagent.ws.protocol;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 서버 → 클라이언트 {@code tool.approval_request}. arguments는 모델이 생성한 원본 문자열.
 * warnings는 승인 전에 확인한 검토할 점 (위험 명령, 지워지는 줄 등, 없으면 빈 목록).
 */
public record ApprovalRequestMessage(
        @JsonProperty("approval_id") String approvalId,
        @JsonProperty("tool_name") String toolName,
        @JsonProperty("arguments") String arguments,
        @JsonProperty("timeout_sec") long timeoutSec,
        @JsonProperty("warnings") List<String> warnings) {

    public ApprovalRequestMessage {
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    @JsonProperty("type")
    public String type() {
        return "tool.approval_request";
    }
}
