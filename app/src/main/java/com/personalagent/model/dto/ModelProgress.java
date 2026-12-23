package com.personalagent.model.dto;

/**
 * 모델 호출 1회의 진행 상황.
 *
 * @param phase    현재 단계
 * @param toolName TOOL_CALL일 때 만들고 있는 도구 이름 (아직 모르면 null), 그 외 null
 * @param chars    이번 호출에서 지금까지 받은 글자 수 (답변 + 생각 + 도구 인자)
 * @param tail     지금까지 받은 생각·답변·도구 인자의 끝부분 (최대 {@link #TAIL_CHARS}자, 공백은 한 칸으로). 없으면 null
 */
public record ModelProgress(Phase phase, String toolName, long chars, String tail) {

    /** 진행 미리보기 길이. */
    public static final int TAIL_CHARS = 200;

    public ModelProgress(Phase phase, String toolName, long chars) {
        this(phase, toolName, chars, null);
    }

    /**
     * WAITING: 다른 호출이 끝나길 기다림 / PROMPT: 요청을 보냄, 첫 청크 전 / REASONING·TEXT·TOOL_CALL: 생성 중 /
     * DONE: 응답을 모두 받음.
     */
    public enum Phase { WAITING, PROMPT, REASONING, TEXT, TOOL_CALL, DONE }

    public static ModelProgress of(Phase phase) {
        return new ModelProgress(phase, null, 0);
    }
}
