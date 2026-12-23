package com.personalagent.orchestrator.dto;

/** 에이전트 루프 결과. LIMIT_EXCEEDED면 text는 null. */
public record LoopResult(Status status, String text) {

    /** 루프 종료 상태. */
    public enum Status { COMPLETED, LIMIT_EXCEEDED }
}
