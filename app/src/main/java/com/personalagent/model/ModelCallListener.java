package com.personalagent.model;

import com.personalagent.model.dto.ModelProgress;

/** 모델 호출 진행 알림. 호출 스레드에서 불리며, 구현은 가볍고 예외를 던지지 않아야 한다. */
@FunctionalInterface
public interface ModelCallListener {

    /** 알림을 받지 않는 리스너. */
    ModelCallListener NONE = p -> { };

    /** 진행 상황 (단계·글자 수). */
    void onProgress(ModelProgress progress);

    /** 답변 텍스트 조각 (생각·도구 인자 제외). 도구 호출 문법이 섞여 있을 수 있다. */
    default void onText(String delta) {
    }
}
