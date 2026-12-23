package com.personalagent.tool.exception;

/** 도구가 오류 코드를 지정해 실패할 때 사용한다 (경로 위반, 파일 없음 등). */
public class ToolFailureException extends RuntimeException {

    private final String code;

    public ToolFailureException(String code, String message) {
        super(message);
        this.code = code;
    }

    /** 도구 오류 코드 (예: PATH_NOT_ALLOWED). */
    public String code() {
        return code;
    }
}
