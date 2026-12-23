package com.personalagent.ws.protocol;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 서버 → 클라이언트 {@code session.started}. client_tools는 web 세션이면 빈 목록.
 * features: 서버가 지원하는 선택 기능 (예: {@value #FEATURE_STEER} — 실행 중인 요청에 메시지 끼워 넣기).
 */
public record SessionStartedMessage(
        @JsonProperty("session_id") String sessionId,
        @JsonProperty("chat_id") Long chatId,
        @JsonProperty("model") String model,
        @JsonProperty("client_tools") List<String> clientTools,
        @JsonProperty("limits") Limits limits,
        @JsonProperty("features") List<String> features) {

    /**
     * 클라이언트가 로컬 승인을 묻는 동안을 {@code tool.approval_state}로 알리면 그 시간을 제한 시간에서 뺌
     * (cli 세션, 작업 호스트. docs/design/approval-safety-design.md 5장).
     */
    public static final String FEATURE_APPROVAL_STATE = "tool.approval_state";

    /** 실행 중인 요청에 chat.steer로 메시지를 끼워 넣을 수 있음 (loop-control-design.md 6장). */
    public static final String FEATURE_STEER = "chat.steer";

    /** pa의 백그라운드 명령이 끝나면 process.exited로 알릴 수 있음 (background-schedule-design.md 2.3). */
    public static final String FEATURE_PROCESS_EXITED = "process.exited";

    /** 클라이언트가 지켜야 할 제한. */
    public record Limits(
            @JsonProperty("max_output_chars") int maxOutputChars,
            @JsonProperty("approval_timeout_sec") long approvalTimeoutSec) {}

    @JsonProperty("type")
    public String type() {
        return "session.started";
    }
}
