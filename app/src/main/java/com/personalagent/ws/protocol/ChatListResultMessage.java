package com.personalagent.ws.protocol;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 서버 → 클라이언트 {@code chat.list.result}. */
public record ChatListResultMessage(
        @JsonProperty("items") List<ChatListItem> items,
        @JsonProperty("has_more") boolean hasMore) {

    @JsonProperty("type")
    public String type() {
        return "chat.list.result";
    }
}
