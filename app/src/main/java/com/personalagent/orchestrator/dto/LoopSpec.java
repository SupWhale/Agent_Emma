package com.personalagent.orchestrator.dto;

import java.util.List;

import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.orchestrator.support.CodeAnswerDetector;

/**
 * 에이전트 루프 1회 실행 사양.
 *
 * @param reportOnLimit   반복 한도에 닿으면 도구 없이 한 번 더 불러 지금까지 한 일과 남은 일을 보고하게 할지 (MCP 작업)
 * @param checkCodeAnswer 코드 블록만 보여 주고 파일에 쓰지 않은 답을 한 번 되물을지 (대화형 pa, {@link CodeAnswerDetector})
 * @param thinking        모델이 생각(reasoning)을 하고 답할지. false면 생각 없이 부른다 (MCP run_task의 thinking: false)
 */
public record LoopSpec(String modelName, String systemPrompt, List<ToolDefinition> tools, int maxSteps,
                       boolean reportOnLimit, boolean checkCodeAnswer, boolean thinking) {

    public LoopSpec(String modelName, String systemPrompt, List<ToolDefinition> tools, int maxSteps) {
        this(modelName, systemPrompt, tools, maxSteps, false, false, true);
    }

    public LoopSpec(String modelName, String systemPrompt, List<ToolDefinition> tools, int maxSteps,
                    boolean reportOnLimit) {
        this(modelName, systemPrompt, tools, maxSteps, reportOnLimit, false, true);
    }

    public LoopSpec(String modelName, String systemPrompt, List<ToolDefinition> tools, int maxSteps,
                    boolean reportOnLimit, boolean checkCodeAnswer) {
        this(modelName, systemPrompt, tools, maxSteps, reportOnLimit, checkCodeAnswer, true);
    }

    /** 도구 없이 텍스트로만 답하게 하는 사양. */
    public LoopSpec withoutTools() {
        return new LoopSpec(modelName, systemPrompt, List.of(), maxSteps, reportOnLimit, checkCodeAnswer, thinking);
    }
}
