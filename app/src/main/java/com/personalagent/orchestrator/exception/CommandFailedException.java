package com.personalagent.orchestrator.exception;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;

/** MCP commands의 명령이 실패해 멈춤 (COMMAND_FAILED). report는 서버가 만든 실행 결과 보고. */
public class CommandFailedException extends AgentException {

    private final String report;

    public CommandFailedException(String report) {
        super(ErrorCode.COMMAND_FAILED, report);
        this.report = report;
    }

    public String report() {
        return report;
    }
}
