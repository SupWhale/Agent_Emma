package com.personalagent.ws.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 서버 → 클라이언트 {@code chat.notice}: 요청 없이 생긴 assistant 메시지 (백그라운드 명령의 끝·예약 작업 결과 알림,
 * background-schedule-design.md 2.3·3.5). {@code chat.reply}와 달리 요청의 끝이 아니다. 이력에는 assistant 답과 같은 항목으로 나온다.
 */
public record ChatNoticeMessage(
        @JsonProperty("chat_id") Long chatId,
        @JsonProperty("text") String text) {

    @JsonProperty("type")
    public String type() {
        return "chat.notice";
    }
}
