package com.personalagent.tool.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** ToolErrors: 거절 문구와 오류 코드 추출. */
class ToolErrorsTest {

    @Test
    void 거절_결과는_실행하지_않았음과_재시도_금지를_명시() {
        String r = ToolErrors.rejected("사용자가 승인하지 않아");
        assertThat(ToolErrors.codeOf(r)).hasValue("REJECTED");
        assertThat(r).contains("사용자가 승인하지 않아 실행하지 않았습니다(변경 없음)").contains("다시 시도하지 말고");
    }

    @Test
    void 오류_JSON에서만_코드를_추출() {
        assertThat(ToolErrors.codeOf(ToolErrors.of("TIMEOUT", "느림"))).hasValue("TIMEOUT");
        assertThat(ToolErrors.codeOf("hello")).isEmpty();
        assertThat(ToolErrors.codeOf("{\"written_bytes\":3}")).isEmpty();
        assertThat(ToolErrors.codeOf("{\"error\":\"x\"}")).isEmpty();   // message 없음 → 도구 출력으로 간주
        assertThat(ToolErrors.codeOf("{broken")).isEmpty();
        assertThat(ToolErrors.codeOf(null)).isEmpty();
    }
}
