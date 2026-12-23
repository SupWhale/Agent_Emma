package com.personalagent.ws.protocol;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 서버 → 클라이언트 {@code chat.history.result}. role은 user / assistant. */
public record ChatHistoryResultMessage(
        @JsonProperty("chat_id") Long chatId,
        @JsonProperty("messages") List<Item> messages) {

    /** 이력 1건. */
    public record Item(
            @JsonProperty("role") String role,
            @JsonProperty("text") String text,
            @JsonProperty("created_at") String createdAt) {}

    @JsonProperty("type")
    public String type() {
        return "chat.history.result";
    }
}
