package com.personalagent.ws.protocol;

/** 클라이언트 → 서버 {@code approval.response}. */
public record ApprovalResponse(String approvalId, boolean approved) {
}
