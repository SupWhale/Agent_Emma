package com.personalagent.chat.dto;

import java.time.OffsetDateTime;
import java.util.List;

import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;

/**
 * 감독용 상세 이력 1건 (MCP get_chat_history).
 *
 * @param toolCalls       ASSISTANT의 도구 호출 (인자 포함). 없으면 빈 목록
 * @param result          TOOL 결과 (resultChars가 최대 길이를 넘으면 잘림)
 * @param resultChars     TOOL 결과 전체 길이
 * @param resultTruncated TOOL 결과를 잘랐는지
 */
public record DetailedHistoryItem(Role role, String text, List<ToolCallRequest> toolCalls, String toolCallId,
                                  String toolName, String result, int resultChars, boolean resultTruncated,
                                  OffsetDateTime createdAt) {
}
