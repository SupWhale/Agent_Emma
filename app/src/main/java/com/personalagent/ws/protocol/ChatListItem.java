package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** chat.list.result의 항목. 시각은 Asia/Seoul 오프셋의 ISO-8601 문자열. */
public record ChatListItem(
        @JsonProperty("chat_id") Long chatId,
        @JsonProperty("title") String title,
        @JsonProperty("client_type") String clientType,
        @JsonProperty("workspace_name") String workspaceName,
        @JsonProperty("created_at") String createdAt,
        @JsonProperty("updated_at") String updatedAt,
        @JsonProperty("message_count") long messageCount,
        @JsonProperty("running") boolean running) {
}
