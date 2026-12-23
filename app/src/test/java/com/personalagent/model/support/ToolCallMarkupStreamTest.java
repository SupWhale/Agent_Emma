package com.personalagent.model.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ToolCallMarkupStreamTest {

    static String feed(String... parts) {
        ToolCallMarkupStream f = new ToolCallMarkupStream();
        StringBuilder out = new StringBuilder();
        for (String p : parts) {
            out.append(f.accept(p));
        }
        return out.toString();
    }

    @Test
    void 문법이_없으면_그대로() {
        assertThat(feed("안녕", "하세요 <b>굵게</b>")).isEqualTo("안녕하세요 <b>굵게</b>");
    }

    @Test
    void 여는_표시부터_닫는_표시까지_제거() {
        assertThat(feed("확인 <|tool_call>call:x{}<tool_call|> 끝")).isEqualTo("확인  끝");
        assertThat(feed("a<tool_call>{\"name\":\"x\"}</tool_call>b")).isEqualTo("ab");
    }

    @Test
    void 조각_경계에_걸친_표시도_제거() {
        assertThat(feed("확인 <|to", "ol_call>call:x{}<tool", "_call|> 끝")).isEqualTo("확인  끝");
        assertThat(feed("a<", "tool_call>x</tool_", "call>b")).isEqualTo("ab");
    }

    @Test
    void 여는_표시처럼_보였지만_아니면_보류했다가_내보냄() {
        ToolCallMarkupStream f = new ToolCallMarkupStream();
        assertThat(f.accept("a <|to")).isEqualTo("a ");
        assertThat(f.accept("p")).isEqualTo("<|top");
    }

    @Test
    void 닫는_표시가_없으면_끝까지_내보내지_않음() {
        assertThat(feed("답 <|tool_call>call:x{", "계속")).isEqualTo("답 ");
    }
}
