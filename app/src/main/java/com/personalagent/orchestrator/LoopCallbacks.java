package com.personalagent.orchestrator;

import java.util.List;
import java.util.Optional;

import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.dto.AgentStatus;

/** 메인/워커가 루프 동작을 다르게 처리하기 위한 콜백. */
public interface LoopCallbacks {

    /** 메시지 생성 시 호출 (메인: MySQL 저장 / 워커: 무시). */
    void onMessage(AgentMessage message);

    /** 도구·워커 호출. 예외를 던지지 않고 결과 문자열을 반환한다. */
    String dispatch(ToolCallRequest call);

    /** 클라이언트 상태 알림. */
    void onStatus(AgentStatus status, String detail);

    /** 모델 호출 진행 (스트리밍일 때 청크마다, 다른 호출 대기 시). 빈도 제한은 받는 쪽이 한다. */
    default void onModelProgress(ModelProgress progress) {
    }

    /** 모델 답변 텍스트 조각 (스트리밍일 때). 도구 호출 문법이 섞여 있을 수 있다. */
    default void onModelText(String delta) {
    }

    /** step번째 단계(모델 호출)를 시작함 (1부터, 반복 한도 maxSteps). */
    default void onStep(int step, int maxSteps) {
    }

    /**
     * 모델이 도구 없이 끝내려 할 때 한 번 확인한다. 있으면 그 말로 한 번 되묻는다(저장하지 않음).
     * MCP 작업: 미리 승인한 명령 중 부르지 않은 것이 있을 때.
     */
    default Optional<String> beforeFinish() {
        return Optional.empty();
    }

    /** 사용자가 실행 중에 끼워 넣은 메시지를 꺼낸다 (메인 웹·CLI 요청만, loop-control-design.md 6장). */
    default List<String> takeSteers() {
        return List.of();
    }

    /** 도구 결과마다 확인한다. 있으면 그 응답의 도구 호출까지만 실행하고 이 말을 답으로 끝낸다 (MCP stop_when). */
    default Optional<String> stopAfter(ToolCallRequest call, String result) {
        return Optional.empty();
    }

    /**
     * 이번 작업에서 요청자에게 받은 지적 (MCP retry 거절 사유). 모델을 부를 때마다 이번 요청 메시지 끝에 목록으로 붙인다(저장하지 않음).
     * 거절 사유가 바로 다음 파일에서 잊히는 것을 막기 위함 (docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-4).
     */
    default List<String> taskNotes() {
        return List.of();
    }
}
