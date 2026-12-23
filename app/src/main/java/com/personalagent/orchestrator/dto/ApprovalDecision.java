package com.personalagent.orchestrator.dto;

/**
 * 위험 도구 승인 결과.
 *
 * @param approved 실행해도 되는지
 * @param reason   거절 이유 (승인이면 null). 모델에 전달하는 REJECTED·REVISE_REQUESTED 결과에 들어간다
 * @param revise   거절하되 작업을 끝내지 않고, 사유대로 고쳐서 다시 요청하게 할지 (MCP 요청자의 retry)
 */
public record ApprovalDecision(boolean approved, String reason, boolean revise) {

    private static final ApprovalDecision APPROVED = new ApprovalDecision(true, null, false);

    public ApprovalDecision(boolean approved, String reason) {
        this(approved, reason, false);
    }

    public static ApprovalDecision approve() {
        return APPROVED;
    }

    public static ApprovalDecision reject(String reason) {
        return new ApprovalDecision(false, reason, false);
    }

    /** 실행하지 않고, 모델이 사유대로 고쳐 같은 단계를 다시 시도하게 한다. */
    public static ApprovalDecision revise(String reason) {
        return new ApprovalDecision(false, reason, true);
    }
}
