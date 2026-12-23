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

/** 도구 호출 없이 "다음에 할 일"만 말하거나, 빈 답이거나, 해석하지 못한 도구 호출만 낸 답이면 끝내지 않고 다시 묻기. */
class AgentLoopContinueTest {

    final AgentProperties props = TestProps.create(Path.of("."));
    final FakeModelStrategy fake = new FakeModelStrategy("local");
    final AgentLoop loop = new AgentLoop(new ModelRouter(List.of(fake), 0, Duration.ofMillis(1)),
            new ContextFitter(props),
            new ChangeTools(new ToolRegistry(List.of()), new ClientToolCatalog(props)), props);
    final List<ToolDefinition> tools = List.of(new ToolDefinition("file_read", "읽기", "{\"type\":\"object\"}"));
    final List<AgentMessage> saved = new ArrayList<>();

    final LoopCallbacks cb = new LoopCallbacks() {
        public void onMessage(AgentMessage message) { saved.add(message); }
        public String dispatch(ToolCallRequest call) { return "내용"; }
        public void onStatus(AgentStatus status, String detail) {}
    };

    static ToolCallRequest read(String id) {
        return new ToolCallRequest(id, "file_read", "{\"path\":\"main.js\"}");
    }

    static List<AgentMessage> history() {
        return new ArrayList<>(List.of(AgentMessage.user("데스크톱 앱 개발 진행해")));
    }

    LoopResult run(int maxSteps) {
        return loop.run(new LoopSpec("local", "sys", tools, maxSteps), history(), cb);
    }

    @Test
    void 다음_할_일만_말하고_끝나면_다시_묻고_그_답과_되묻는_말은_저장하지_않음() {
        fake.reply(ModelReply.text("먼저 main.js의 내용을 확인하겠습니다."))
                .reply(ModelReply.toolCalls(read("c1")))
                .reply(ModelReply.text("main.js를 확인했고 문제가 없습니다."));

        LoopResult result = run(10);

        assertThat(result.status()).isEqualTo(LoopResult.Status.COMPLETED);
        assertThat(result.text()).isEqualTo("main.js를 확인했고 문제가 없습니다.");
        List<AgentMessage> second = fake.invocations().get(1).history();
        assertThat(second.get(second.size() - 2).text()).isEqualTo("먼저 main.js의 내용을 확인하겠습니다.");
        assertThat(second.getLast().role()).isEqualTo(Role.USER);
        assertThat(second.getLast().text()).startsWith("[자동 진행]").contains("말한 작업을 지금 도구로 실행하세요");
        assertThat(saved).extracting(AgentMessage::text).doesNotContain("먼저 main.js의 내용을 확인하겠습니다.");
        assertThat(saved).noneMatch(m -> m.role() == Role.USER);
    }

    @Test
    void 빈_답이면_대신하는_말을_넣고_다시_물어_역할이_번갈아_옴() {
        fake.reply(ModelReply.text(""))
                .reply(ModelReply.text("작업을 마쳤습니다."));

        LoopResult result = run(10);

        assertThat(result.text()).isEqualTo("작업을 마쳤습니다.");
        List<AgentMessage> second = fake.invocations().get(1).history();
        assertThat(second).extracting(AgentMessage::role).containsExactly(Role.USER, Role.ASSISTANT, Role.USER);
        assertThat(second.get(1).text()).isEqualTo(AgentLoop.EMPTY_REPLY);
        assertThat(second.getLast().text()).contains("방금 응답이 비어 있었습니다");
    }

    @Test
    void 해석하지_못한_도구_호출을_지운_답이면_다시_호출하라고_묻는다() {
        fake.reply(new ModelReply("파일을 읽습니다.", List.of(), true))
                .reply(ModelReply.toolCalls(read("c1")))
                .reply(ModelReply.text("읽었습니다."));

        LoopResult result = run(10);

        assertThat(result.text()).isEqualTo("읽었습니다.");
        assertThat(fake.invocations().get(1).history().getLast().text()).contains("해석하지 못해 실행하지 못했습니다");
    }

    @Test
    void 사용자에게_묻거나_작업을_마친_답은_그대로_끝낸다() {
        fake.reply(ModelReply.text("다음 단계로 진행할까요?"));
        assertThat(run(10).text()).isEqualTo("다음 단계로 진행할까요?");

        fake.reply(ModelReply.text("테스트가 모두 통과했습니다."));
        assertThat(run(10).text()).isEqualTo("테스트가 모두 통과했습니다.");
        assertThat(fake.invocations()).hasSize(2);
    }

    @Test
    void 요청당_세_번까지만_다시_묻고_네_번째는_그대로_끝낸다() {
        fake.otherwise(() -> ModelReply.text("이어서 작성하겠습니다."));

        LoopResult result = run(10);

        assertThat(result.status()).isEqualTo(LoopResult.Status.COMPLETED);
        assertThat(result.text()).isEqualTo("이어서 작성하겠습니다.");
        assertThat(fake.invocations()).hasSize(AgentLoop.MAX_CONTINUE_NUDGES + 1);
        assertThat(saved).extracting(AgentMessage::text).containsExactly("이어서 작성하겠습니다.");
    }

    @Test
    void 도구가_없거나_마지막_단계면_다시_묻지_않는다() {
        fake.reply(ModelReply.text("확인하겠습니다."));
        assertThat(loop.run(new LoopSpec("local", "sys", List.of(), 10), history(), cb).text())
                .isEqualTo("확인하겠습니다.");

        fake.reply(ModelReply.text("확인하겠습니다."));
        assertThat(run(1).text()).isEqualTo("확인하겠습니다.");
        assertThat(fake.invocations()).hasSize(2);
    }
}
