package com.personalagent.orchestrator.support;

/**
 * 파일에 써야 할 코드를 답에만 적었는지 판단한다 (docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-2).
 * chat 122에서 코드를 대화창에만 쓰고 저장하지 않은 답이 있었다. 대화형 pa에서 이런 답이 오고 이번 요청에
 * 성공한 file_write·file_edit가 없으면 AgentLoop가 한 번 되묻는다. 할 일만 말하고 멈춘 답은 {@link NextActionDetector}가 맡는다.
 * 사용자에게 진행 여부·선택을 묻는 답({@link ChangeClaimDetector#asksUser})과 짧게 인용한 코드는 해당 없다.
 */
public final class CodeAnswerDetector {

    /** 코드 블록이 이 줄 수 이상이면 파일에 쓸 코드를 답에 적은 것으로 본다 (짧게 인용한 코드는 제외). */
    static final int CODE_LINES = 10;

    /** 코드를 답에만 적고 파일에 쓰지 않았을 때 되묻는 말 (대화 기록에는 저장하지 않음). */
    public static final String NUDGE = "[자동 확인] 방금 답변에 코드 블록이 있지만 이번 요청에서 file_write·file_edit가 "
            + "실행되지 않아 파일은 그대로입니다. 방금 답변과 이 확인 메시지는 사용자에게 전달되지 않았으니 언급하거나 사과하지 마세요. "
            + "사용자가 파일을 만들거나 고치라고 했다면 코드를 답에 옮겨 적지 말고 지금 file_write·file_edit로 쓰세요. "
            + "설명이나 예시만 요청받았다면 방금 답을 그대로 다시 쓰세요.";

    private CodeAnswerDetector() {
    }

    /** 파일에 쓸 만한 길이({@value #CODE_LINES}줄 이상)의 코드 블록이 있고, 사용자에게 묻는 답이 아니면 true. */
    public static boolean showsCode(String text) {
        return text != null && largestCodeBlock(text) >= CODE_LINES && !ChangeClaimDetector.asksUser(text);
    }

    /** ``` 코드 블록 중 가장 긴 것의 줄 수 (닫히지 않은 블록도 셈). */
    static int largestCodeBlock(String text) {
        int largest = 0;
        int lines = -1;
        for (String line : text.split("\n", -1)) {
            if (line.strip().startsWith("```")) {
                if (lines < 0) {
                    lines = 0;
                } else {
                    largest = Math.max(largest, lines);
                    lines = -1;
                }
            } else if (lines >= 0) {
                lines++;
            }
        }
        return Math.max(largest, lines);
    }
}
