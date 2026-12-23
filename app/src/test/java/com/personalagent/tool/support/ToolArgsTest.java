package com.personalagent.tool.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.personalagent.tool.exception.ToolFailureException;

class ToolArgsTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    static JsonNode args(String json) {
        return JSON.readTree(json);
    }

    @Test
    void 인자_문자열에_섞인_모델_제어_토큰을_중첩까지_찾음() {
        assertThat(ToolArgs.controlToken(args("{\"command\":\"Get-ChildItem <|\\\"|>x\"}"))).hasValue("<|\"|>");
        assertThat(ToolArgs.controlToken(args("{\"a\":{\"b\":[\"ok\",\"x<end_of_turn>\"]}}"))).hasValue("<end_of_turn>");
        // 정상 코드: 하스켈 <|>, 비교 연산, HTML
        assertThat(ToolArgs.controlToken(args("{\"new_str\":\"a <|> b; if (x<y && y>z) {} <div>\"}"))).isEmpty();
    }

    @Test
    void 선택_불리언() {
        assertThat(ToolArgs.optionalBoolean(args("{}"), "append", false)).isFalse();
        assertThat(ToolArgs.optionalBoolean(args("{\"append\":true}"), "append", false)).isTrue();
        assertThatThrownBy(() -> ToolArgs.optionalBoolean(args("{\"append\":\"yes\"}"), "append", false))
                .isInstanceOf(ToolFailureException.class);
    }
}
