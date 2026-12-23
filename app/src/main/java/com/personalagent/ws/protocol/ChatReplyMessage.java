package com.personalagent.ws.protocol;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 서버 → 클라이언트 {@code chat.reply}. 모델의 답변과 무관한 실제 결과를 함께 보낸다.
 * tool_count: 이번 요청의 도구 실행 횟수, changes: 실제로 실행된 변경 작업, tool_errors: 실행되지 않았거나 실패한 도구.
 */
public record ChatReplyMessage(
        @JsonProperty("chat_id") Long chatId,
        @JsonProperty("text") String text,
        @JsonProperty("tool_count") int toolCount,
        @JsonProperty("changes") List<ToolChange> changes,
        @JsonProperty("tool_errors") List<ToolFailure> toolErrors) {

    @JsonProperty("type")
    public String type() {
        return "chat.reply";
    }
}
