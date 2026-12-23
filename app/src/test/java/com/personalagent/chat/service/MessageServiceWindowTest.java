package com.personalagent.chat.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;

/** 이력 윈도우 단위 테스트. */
class MessageServiceWindowTest {

    @Test
    void 최대_개수_이하면_그대로() {
        List<AgentMessage> all = List.of(AgentMessage.user("a"), AgentMessage.assistant("b", List.of()));
        assertThat(MessageService.window(all, 40)).isEqualTo(all);
    }

    @Test
    void 초과하면_최근_N개_중_첫_USER부터() {
        List<AgentMessage> all = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            all.add(AgentMessage.user("u" + i));
            all.add(AgentMessage.assistant(null, List.of(new ToolCallRequest("c" + i, "t", "{}"))));
            all.add(AgentMessage.tool("c" + i, "t", "r"));
            all.add(AgentMessage.assistant("a" + i, List.of()));
        }
        // 20개 중 최근 6개 → 시작이 TOOL(c3)이므로 다음 USER(u4)로 이동
        List<AgentMessage> w = MessageService.window(all, 6);
        assertThat(w.getFirst().role()).isEqualTo(Role.USER);
        assertThat(w.getFirst().text()).isEqualTo("u4");
        assertThat(w).hasSize(4);
    }

    @Test
    void 윈도우_안에_USER가_없으면_앞쪽_마지막_USER부터() {
        List<AgentMessage> all = new ArrayList<>();
        all.add(AgentMessage.user("u0"));
        for (int i = 0; i < 10; i++) {
            all.add(AgentMessage.assistant(null, List.of(new ToolCallRequest("c" + i, "t", "{}"))));
            all.add(AgentMessage.tool("c" + i, "t", "r"));
        }
        List<AgentMessage> w = MessageService.window(all, 4);
        assertThat(w.getFirst().text()).isEqualTo("u0");
        assertThat(w).hasSize(21);
    }
}
