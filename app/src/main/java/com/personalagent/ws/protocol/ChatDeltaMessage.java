package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 서버 → 클라이언트 {@code chat.delta}: 만들어지고 있는 답변의 새 조각 ({@code client.features}에 chat.delta가 있을 때만).
 * draft_id가 바뀌면 이전 임시 답변을 버린다. 최종 답변은 chat.reply다.
 */
public record ChatDeltaMessage(
        @JsonProperty("draft_id") int draftId,
        @JsonProperty("text") String text) {

    @JsonProperty("type")
    public String type() {
        return "chat.delta";
    }
}
