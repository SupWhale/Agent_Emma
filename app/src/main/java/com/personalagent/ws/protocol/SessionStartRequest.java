package com.personalagent.ws.protocol;

import com.personalagent.orchestrator.dto.ClientInfo;

/**
 * 클라이언트 → 서버 {@code session.start}. chatId가 null이면 새 대화, model이 null이면 기본 모델.
 * client가 없으면 web 클라이언트로 간주한다.
 */
public record SessionStartRequest(Long chatId, String model, ClientInfo client) {
}
