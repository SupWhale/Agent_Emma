package com.personalagent.model.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 텍스트로 새어 나온 도구 호출 문법 제거. */
class ToolCallMarkupTest {

    @Test
    void Gemma와_Hermes_형식_제거() {
        assertThat(ToolCallMarkup.strip("수정하겠습니다.\n<|tool_call>call:file_edit{path:<|\"|>calc.py<|\"|>}<tool_call|>"))
                .isEqualTo("수정하겠습니다.");
        assertThat(ToolCallMarkup.strip("앞 <tool_call>{\"name\":\"x\"}</tool_call> 뒤")).isEqualTo("앞  뒤");
    }

    @Test
    void 닫는_표시가_없으면_끝까지_제거하고_없으면_그대로() {
        assertThat(ToolCallMarkup.strip("설명입니다\n<|tool_call>call:file_edit{path:")).isEqualTo("설명입니다");
        assertThat(ToolCallMarkup.strip("그대로 둡니다  ")).isEqualTo("그대로 둡니다  ");
        assertThat(ToolCallMarkup.strip(null)).isNull();
    }
}
