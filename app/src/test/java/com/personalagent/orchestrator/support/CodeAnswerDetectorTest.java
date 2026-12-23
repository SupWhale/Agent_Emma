package com.personalagent.orchestrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 코드를 답에만 적은 답 판별 (docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-2). */
class CodeAnswerDetectorTest {

    @Test
    void 코드_블록은_열_줄_이상이고_묻는_답이_아닐_때만() {
        String code = "```js\n" + "x();\n".repeat(CodeAnswerDetector.CODE_LINES) + "```";
        assertThat(CodeAnswerDetector.showsCode("controller.js입니다.\n\n" + code)).isTrue();
        assertThat(CodeAnswerDetector.showsCode("잘린 답\n```js\n" + "x();\n".repeat(CodeAnswerDetector.CODE_LINES))).isTrue();
        assertThat(CodeAnswerDetector.showsCode("문제는 여기입니다:\n```js\nx();\ny();\n```")).isFalse();
        assertThat(CodeAnswerDetector.showsCode(code + "\n\n다음 단계로 진행할까요?")).isFalse();
        assertThat(CodeAnswerDetector.showsCode(null)).isFalse();
    }
}
