package com.personalagent.redis.dto;

import java.time.OffsetDateTime;

/** WebSocket 연결 1개에 대응하는 채팅 세션. */
public record ChatSession(
        String sessionId,
        Long chatId,
        OffsetDateTime createdDt,
        String userId,
        String model,
        String agentId,
        OffsetDateTime updatedDt) {
}
