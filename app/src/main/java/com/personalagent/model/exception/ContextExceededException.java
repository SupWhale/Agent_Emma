package com.personalagent.model.exception;

/** 모델 서버가 입력이 컨텍스트 크기를 넘는다고 거부함. AgentLoop가 이력을 더 줄여 한 번 다시 시도한다. */
public class ContextExceededException extends RuntimeException {

    public ContextExceededException(String message, Throwable cause) {
        super(message, cause);
    }
}
