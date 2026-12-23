package com.personalagent.chat.dto;

import java.time.OffsetDateTime;

import com.personalagent.model.dto.Role;

/** 이어가기 화면에 보여줄 대화 이력 1건 (USER, 텍스트가 있는 ASSISTANT만). */
public record HistoryItem(Role role, String text, OffsetDateTime createdAt) {
}
