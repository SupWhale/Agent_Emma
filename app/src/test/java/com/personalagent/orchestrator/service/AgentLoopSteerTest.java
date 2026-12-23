package com.personalagent.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedList;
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

/** 실행 중 끼워 넣기 (loop-control-design.md 6장, S1). */
class AgentLoopSteerTest {

    final AgentProperties props = TestProps.create(Path.of("."));
    final FakeModelStrategy fake = new FakeModelStrategy("local");
    final AgentLoop loop = new AgentLoop(new ModelRouter(List.of(fake), 0, Duration.ofMillis(1)),
            new ContextFitter(props),
            new ChangeTools(new ToolRegistry(List.of()), new ClientToolCatalog(props)), props);
    final List<ToolDefinition> tools = List.of(new ToolDefinition("file_list", "목록", "{\"type\":\"object\"}"));
    final List<AgentMessage> saved = new ArrayList<>();
    final List<String> details = new ArrayList<>();
    /** takeSteers를 부를 때마다 하나씩 꺼내 주는 끼워 넣은 말 묶음. */
    final LinkedList<List<String>> steers = new LinkedList<>();

    final LoopCallbacks cb = new LoopCallbacks() {
        public void onMessage(AgentMessage message) { saved.add(message); }
        public String dispatch(ToolCallRequest call) { return "{\"entries\":[]}"; }
        public void onStatus(AgentStatus status, String detail) { details.add(detail); }
        public List<String> takeSteers() { return steers.isEmpty() ? List.of() : steers.removeFirst(); }
    };

    static List<AgentMessage> history() {
        return new ArrayList<>(List.of(AgentMessage.user("폴더를 보여줘")));
    }

    static ToolCallRequest list(String id) {
        return new ToolCallRequest(id, "file_list", "{\"path\":\".\"}");
    }

    @Test
    void S1_도구_실행_중에_온_말은_다음_모델_호출_전에_사용자_메시지로_저장하고_상태에_알림() {
        // 1단계 전에는 요청(사용자 메시지)이 끝이라 꺼내지 않는다
        steers.add(List.of("src만 봐", "숨김 파일 빼고"));   // 2단계 전
        fake.reply(ModelReply.toolCalls(list("c1"))).reply(ModelReply.text("src 목록입니다"));

        LoopResult result = loop.run(new LoopSpec("local", "sys", tools, 5), history(), cb);

        assertThat(result.text()).isEqualTo("src 목록입니다");
        List<AgentMessage> second = fake.invocations().get(1).history();
        List<AgentMessage> last = second.subList(second.size() - 3, second.size());
        assertThat(last).extracting(AgentMessage::role).containsExactly(Role.TOOL, Role.USER, Role.USER);
        assertThat(last.subList(1, 3)).extracting(AgentMessage::text).containsExactly("src만 봐", "숨김 파일 빼고");
        assertThat(saved).filteredOn(m -> m.role() == Role.USER).extracting(AgentMessage::text)
                .containsExactly("src만 봐", "숨김 파일 빼고");
        assertThat(details).containsExactly(null, AgentLoop.STEER_DETAIL);
    }

    @Test
    void S1_끝내려던_답_뒤에_말이_있으면_답을_저장하고_한_단계_더() {
        steers.add(List.of("하나 더: 크기도 알려줘"));   // 끝내려 할 때
        fake.reply(ModelReply.text("목록입니다")).reply(ModelReply.text("크기까지 알려드립니다"));

        LoopResult result = loop.run(new LoopSpec("local", "sys", tools, 5), history(), cb);

        assertThat(result.text()).isEqualTo("크기까지 알려드립니다");
        assertThat(saved).extracting(AgentMessage::role, AgentMessage::text).containsExactly(
                tuple(Role.ASSISTANT, "목록입니다"),
                tuple(Role.USER, "하나 더: 크기도 알려줘"),
                tuple(Role.ASSISTANT, "크기까지 알려드립니다"));
        assertThat(details).containsExactly(null, AgentLoop.STEER_DETAIL);
    }

    @Test
    void S1_마지막_단계면_더_하지_않고_바로_앞이_사용자_메시지면_꺼내지_않음() {
        fake.reply(ModelReply.text("목록입니다"));

        // 첫 단계 전에는 요청(사용자 메시지)이 끝이라 꺼내지 않고, 단계가 1개뿐이라 끝낼 때도 꺼내지 않는다
        steers.add(List.of("남은 말"));
        LoopResult result = loop.run(new LoopSpec("local", "sys", tools, 1), history(), cb);

        assertThat(result.text()).isEqualTo("목록입니다");
        assertThat(steers).containsExactly(List.of("남은 말"));
        assertThat(fake.invocations()).hasSize(1);
    }
}
