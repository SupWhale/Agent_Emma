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
import com.personalagent.orchestrator.dto.LoopResult;
import com.personalagent.orchestrator.dto.LoopSpec;
import com.personalagent.tool.client.service.ClientToolCatalog;
import com.personalagent.tool.service.ChangeTools;
import com.personalagent.tool.service.ToolRegistry;

/** 반복 한도: 단계 알림, 한도에 닿은 뒤 보고 (MCP 작업). */
class AgentLoopLimitTest {

    final AgentProperties props = TestProps.create(Path.of("."));
    final FakeModelStrategy fake = new FakeModelStrategy("local");
    final AgentLoop loop = new AgentLoop(new ModelRouter(List.of(fake), 0, Duration.ofMillis(1)),
            new ContextFitter(props),
            new ChangeTools(new ToolRegistry(List.of()), new ClientToolCatalog(props)), props);
    final List<ToolDefinition> tools = List.of(new ToolDefinition("file_read", "읽기", "{\"type\":\"object\"}"));
    final List<AgentMessage> saved = new ArrayList<>();
    final List<String> steps = new ArrayList<>();
    final LoopCallbacks cb = new LoopCallbacks() {
        public void onMessage(AgentMessage message) { saved.add(message); }
        public String dispatch(ToolCallRequest call) { return "ok"; }
        public void onStatus(AgentStatus status, String detail) {}
        public void onStep(int step, int maxSteps) { steps.add(step + "/" + maxSteps); }
    };

    static List<AgentMessage> history() {
        return new ArrayList<>(List.of(AgentMessage.user("파일 세 개 읽어")));
    }

    static ModelReply read() {
        return ModelReply.toolCalls(new ToolCallRequest(null, "file_read", "{\"path\":\"a\"}"));
    }

    @Test
    void 단계마다_알리고_한도에_닿으면_LIMIT_EXCEEDED_보고는_없음() {
        fake.otherwise(AgentLoopLimitTest::read);

        LoopResult result = loop.run(new LoopSpec("local", "sys", tools, 3), history(), cb);

        assertThat(result.status()).isEqualTo(LoopResult.Status.LIMIT_EXCEEDED);
        assertThat(result.text()).isNull();
        assertThat(fake.invocations()).hasSize(3);
        assertThat(steps).containsExactly("1/3", "2/3", "3/3");
    }

    @Test
    void reportOnLimit이면_도구_없이_한_번_더_불러_한_일과_남은_일을_보고받아_저장() {
        fake.reply(read()).reply(read()).reply(ModelReply.text("a를 두 번 읽었고, b와 c가 남았습니다"));

        LoopResult result = loop.run(new LoopSpec("local", "sys", tools, 2, true), history(), cb);

        assertThat(result.status()).isEqualTo(LoopResult.Status.LIMIT_EXCEEDED);
        assertThat(result.text()).isEqualTo("a를 두 번 읽었고, b와 c가 남았습니다");
        FakeModelStrategy.Invocation last = fake.invocations().getLast();
        assertThat(last.tools()).isEmpty();
        assertThat(last.history().getLast().role()).isEqualTo(Role.USER);
        assertThat(last.history().getLast().text()).contains("단계 한도(2단계)");
        // 덧붙인 말은 저장하지 않고, 보고는 저장한다
        assertThat(saved.getLast().text()).isEqualTo("a를 두 번 읽었고, b와 c가 남았습니다");
        assertThat(saved).noneMatch(m -> m.role() == Role.USER);
    }
}
