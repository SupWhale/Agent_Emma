package com.personalagent.ws.protocol;

/** 클라이언트 → 서버 {@code chat.send}. */
public record ChatSendRequest(String text) {
}
