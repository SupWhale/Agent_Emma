package com.personalagent.model.exception;

/** 응답이 출력 한도(max_tokens)에 걸려 잘림 (finish_reason=length). 잘린 응답은 쓰지 않는다. 재시도하지 않는다. */
public class ModelOutputLimitException extends RuntimeException {

    private final int maxOutputTokens;

    public ModelOutputLimitException(int maxOutputTokens) {
        super("모델 응답이 출력 한도(" + maxOutputTokens + "토큰)를 넘어 잘렸습니다");
        this.maxOutputTokens = maxOutputTokens;
    }

    public int maxOutputTokens() {
        return maxOutputTokens;
    }
}
