package com.personalagent.common.exception;

/** {@link ErrorCode}를 가진 런타임 예외. */
public class AgentException extends RuntimeException {

    private final ErrorCode code;

    public AgentException(ErrorCode code) {
        this(code, code.defaultMessage());
    }

    public AgentException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public AgentException(ErrorCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /** 오류 코드. */
    public ErrorCode code() {
        return code;
    }
}
