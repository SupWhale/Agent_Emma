package com.personalagent.model.exception;

/** 모델 서버 연결 실패, 타임아웃, 5xx 응답. ModelRouter가 재시도한다. */
public class ModelUnavailableException extends RuntimeException {

    public ModelUnavailableException(String message) {
        super(message);
    }

    public ModelUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
