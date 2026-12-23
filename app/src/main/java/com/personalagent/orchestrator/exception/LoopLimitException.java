package com.personalagent.orchestrator.exception;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;

/** 반복 한도 초과 (LOOP_LIMIT). report는 한도에 닿은 뒤 모델이 정리한 "한 일과 남은 일" (없으면 null). */
public class LoopLimitException extends AgentException {

    private final int maxSteps;
    private final String report;

    public LoopLimitException(int maxSteps, String report) {
        super(ErrorCode.LOOP_LIMIT);
        this.maxSteps = maxSteps;
        this.report = report;
    }

    public int maxSteps() {
        return maxSteps;
    }

    public String report() {
        return report;
    }
}
