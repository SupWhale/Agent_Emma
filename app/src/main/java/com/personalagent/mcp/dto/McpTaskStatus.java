package com.personalagent.mcp.dto;

import java.util.Locale;
import java.util.Optional;

/** MCP 작업 상태. 응답의 status 값은 소문자({@link #value()})다. */
public enum McpTaskStatus {
    QUEUED, RUNNING, WAITING_APPROVAL, COMPLETED, FAILED, CANCELLED;

    public String value() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** 더 바뀌지 않는 상태. */
    public boolean isFinal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED;
    }

    /** run_task·get_task가 기다림을 멈추는 상태: 끝났거나, 호출자의 승인이 필요하다. */
    public boolean needsCaller() {
        return isFinal() || this == WAITING_APPROVAL;
    }

    public static Optional<McpTaskStatus> parse(String value) {
        for (McpTaskStatus s : values()) {
            if (s.value().equals(value)) {
                return Optional.of(s);
            }
        }
        return Optional.empty();
    }
}
