package com.personalagent.orchestrator;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.dto.LoopSpec;

/** 요청 1건을 지켜보는 쪽: 메인 루프가 만든 메시지(ASSISTANT·TOOL)와 모델 호출 진행을 받는다. */
@FunctionalInterface
public interface RunObserver extends Consumer<AgentMessage> {

    /** 메인 루프의 모델 호출 진행 (청크마다 올 수 있음). 빈도 제한은 받는 쪽이 한다. */
    default void onModelProgress(ModelProgress progress) {
    }

    /** 메인 루프가 step번째 모델 호출을 시작함 (1부터, 반복 한도 maxSteps). */
    default void onStep(int step, int maxSteps) {
    }

    /** {@link LoopCallbacks#beforeFinish()}: 모델이 끝내려 할 때 한 번 되물을 말. */
    default Optional<String> beforeFinish() {
        return Optional.empty();
    }

    /** {@link LoopCallbacks#stopAfter}: 이 도구 결과에서 작업을 끝낼지. 끝내면 답이 될 말. */
    default Optional<String> stopAfter(ToolCallRequest call, String result) {
        return Optional.empty();
    }

    /** {@link LoopCallbacks#taskNotes()}: 이번 작업에서 요청자에게 받은 지적. */
    default List<String> taskNotes() {
        return List.of();
    }

    /** 모델이 생각(reasoning)을 하고 답할지 ({@link LoopSpec#thinking()}). MCP run_task의 thinking: false면 false. */
    default boolean thinking() {
        return true;
    }
}
