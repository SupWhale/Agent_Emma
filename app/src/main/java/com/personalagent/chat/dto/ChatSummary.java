package com.personalagent.chat.dto;

import java.time.OffsetDateTime;

/** 대화 목록의 항목. running은 지금 이 대화에서 요청이 처리 중인지 여부. */
public record ChatSummary(Long chatId, String title, String clientType, String workspaceName,
                          OffsetDateTime createdAt, OffsetDateTime updatedAt, long messageCount, boolean running) {
}
