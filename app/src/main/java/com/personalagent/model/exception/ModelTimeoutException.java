package com.personalagent.model.exception;

/** 모델 응답이 read-timeout 안에 끝나지 않음. 같은 요청은 다시 보내도 같은 길이의 응답을 만들므로 ModelRouter가 재시도하지 않는다. */
public class ModelTimeoutException extends ModelUnavailableException {

    public ModelTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
