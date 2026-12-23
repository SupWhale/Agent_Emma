package com.personalagent.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.personalagent.model.dto.ToolCallRequest;

/** AgentLoop 보조 로직 단위 테스트. */
class AgentLoopTest {

    @Test
    void 빈_id와_중복_id를_정규화() {
        List<ToolCallRequest> result = AgentLoop.normalizeIds(List.of(
                new ToolCallRequest(null, "a", "{}"),
                new ToolCallRequest("", "b", "{}"),
                new ToolCallRequest("x", "c", "{}"),
                new ToolCallRequest("x", "d", "{}")));

        assertThat(result).extracting(ToolCallRequest::id).doesNotHaveDuplicates().doesNotContainNull();
        assertThat(result.get(0).id()).matches("call_[0-9a-f]{8}");
        assertThat(result.get(2).id()).isEqualTo("x");
        assertThat(result.get(3).id()).startsWith("call_");
        assertThat(result).extracting(ToolCallRequest::name).containsExactly("a", "b", "c", "d");
    }
}
