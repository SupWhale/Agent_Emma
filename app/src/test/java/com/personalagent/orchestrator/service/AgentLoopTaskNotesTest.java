package com.personalagent.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.personalagent.TestProps;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.FakeModelStrategy;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.model.service.ModelRouter;
import com.personalagent.orchestrator.LoopCallbacks;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.orchestrator.dto.LoopSpec;
import com.personalagent.tool.client.service.ClientToolCatalog;
import com.personalagent.tool.service.ChangeTools;
import com.personalagent.tool.service.ToolRegistry;

/** 요청자가 이번 작업에서 준 지적(MCP retry 거절 사유) 붙이기 (docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-4). */
class AgentLoopTaskNotesTest {

    final AgentProperties props = TestProps.create(Path.of("."));
    final FakeModelStrategy fake = new FakeModelStrategy("local");
    final AgentLoop loop = new AgentLoop(new ModelRouter(List.of(fake), 0, Duration.ofMillis(1)),
            new ContextFitter(props),
            new ChangeTools(new ToolRegistry(List.of()), new ClientToolCatalog(props)), props);
    final List<ToolDefinition> tools = List.of(new ToolDefinition("file_read", "읽기", "{\"type\":\"object\"}"));
    final List<AgentMessage> saved = new ArrayList<>();
    List<String> notes = new ArrayList<>();

    final LoopCallbacks cb = new LoopCallbacks() {
        public void onMessage(AgentMessage message) { saved.add(message); }
        public String dispatch(ToolCallRequest call) {
            notes = List.of("기존 코드는 지우지 말고 더하기만 할 것");   // 이 호출 중에 요청자가 retry로 거절했다고 침
            return "{}";
        }
        public void onStatus(AgentStatus status, String detail) {}
        public List<String> taskNotes() { return notes; }
    };

    static ToolCallRequest read(String id) {
        return new ToolCallRequest(id, "file_read", "{\"path\":\"main.js\"}");
    }

    @Test
    void 요청자의_지적은_모델을_부를_때마다_요청_메시지_끝에_붙고_저장하지_않음() {
        fake.reply(ModelReply.toolCalls(read("c1")))
                .reply(ModelReply.toolCalls(read("c2")))
                .reply(ModelReply.text("끝"));
        List<AgentMessage> history = new ArrayList<>(List.of(AgentMessage.user("이전 질문"),
                AgentMessage.assistant("이전 답", List.of()), AgentMessage.user("데스크톱 앱 이어서 만들어")));

        loop.run(new LoopSpec("local", "sys", tools, 10), history, cb);

        assertThat(fake.invocations().get(0).history().get(2).text()).isEqualTo("데스크톱 앱 이어서 만들어");
        for (int i = 1; i <= 2; i++) {
            List<AgentMessage> input = fake.invocations().get(i).history();
            assertThat(input.get(2).text()).isEqualTo("데스크톱 앱 이어서 만들어\n\n" + AgentLoop.NOTES_HEADER
                    + "\n- 기존 코드는 지우지 말고 더하기만 할 것");
            assertThat(input.get(0).text()).isEqualTo("이전 질문");   // 이전 대화의 요청은 그대로
        }
        assertThat(history.get(2).text()).isEqualTo("데스크톱 앱 이어서 만들어");
        assertThat(saved).filteredOn(m -> m.role() == Role.USER).isEmpty();
    }
}
