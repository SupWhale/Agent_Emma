package com.personalagent.chat.dto;

import java.util.List;

/** 대화 목록 결과. hasMore면 offset을 늘려 더 조회할 수 있다. */
public record ChatListResult(List<ChatSummary> items, boolean hasMore) {
}
