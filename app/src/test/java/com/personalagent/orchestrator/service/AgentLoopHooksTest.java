package com.personalagent.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

/** 끝내기 전 확인(되묻기), 끝 조건(stop_when), 정해진 호출 실행(commands). */
class AgentLoopHooksTest {

    final AgentProperties props = TestProps.create(Path.of("."));
    final FakeModelStrategy fake = new FakeModelStrategy("local");
    final AgentLoop loop = new AgentLoop(new ModelRouter(List.of(fake), 0, Duration.ofMillis(1)),
            new ContextFitter(props),
            new ChangeTools(new ToolRegistry(List.of()), new ClientToolCatalog(props)), props);
    final List<ToolDefinition> tools = List.of(new ToolDefinition("shell_exec", "셸", "{\"type\":\"object\"}"));
    final List<AgentMessage> saved = new ArrayList<>();
    final List<String> dispatched = new ArrayList<>();
    /** 명령 → 셸 결과. 없으면 exit 0, 빈 출력. */
    Map<String, String> results = Map.of();
    Optional<String> nudge = Optional.empty();
    int nudgeAsked;

    final LoopCallbacks cb = new LoopCallbacks() {
        public void onMessage(AgentMessage message) { saved.add(message); }
        public String dispatch(ToolCallRequest call) {
            dispatched.add(call.argumentsJson());
            return results.getOrDefault(call.argumentsJson(), "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\"}");
        }
        public void onStatus(AgentStatus status, String detail) {}
        public Optional<String> beforeFinish() {
            nudgeAsked++;
            return nudge;
        }
        public Optional<String> stopAfter(ToolCallRequest call, String result) {
            return result.contains("DONE") ? Optional.of("stop_when 일치: DONE") : Optional.empty();
        }
    };

    static ToolCallRequest shell(String id, String command) {
        return new ToolCallRequest(id, "shell_exec", "{\"command\":\"" + command + "\"}");
    }

    static List<AgentMessage> history() {
        return new ArrayList<>(List.of(AgentMessage.user("명령 실행")));
    }

    @Test
    void 끝내기_전_확인이_있으면_한_번만_되묻고_되묻는_말은_저장하지_않음() {
        nudge = Optional.of("[자동 확인] b를 실행하지 않았습니다");
        fake.reply(ModelReply.text("완료"))
                .reply(ModelReply.toolCalls(shell("c1", "b")))
                .reply(ModelReply.text("b까지 완료"));

        LoopResult result = loop.run(new LoopSpec("local", "sys", tools, 10), history(), cb);

        assertThat(result.text()).isEqualTo("b까지 완료");
        assertThat(nudgeAsked).isEqualTo(1);
        List<AgentMessage> second = fake.invocations().get(1).history();
        assertThat(second.getLast().text()).isEqualTo("[자동 확인] b를 실행하지 않았습니다");
        assertThat(second.get(second.size() - 2).text()).isEqualTo("완료");
        assertThat(saved).extracting(AgentMessage::text).doesNotContain("완료", "[자동 확인] b를 실행하지 않았습니다");
    }

    @Test
    void 끝_조건이_맞으면_그_응답의_도구까지만_실행하고_모델을_다시_부르지_않음() {
        results = Map.of("{\"command\":\"status\"}", "{\"exit_code\":0,\"stdout\":\"DONE ok\",\"stderr\":\"\"}");
        fake.reply(ModelReply.toolCalls(shell("c1", "start")))
                .reply(ModelReply.toolCalls(shell("c2", "status"), shell("c3", "after")));

        LoopResult result = loop.run(new LoopSpec("local", "sys", tools, 10), history(), cb);

        assertThat(result.status()).isEqualTo(LoopResult.Status.COMPLETED);
        assertThat(result.text()).isEqualTo("stop_when 일치: DONE");
        assertThat(fake.invocations()).hasSize(2);
        assertThat(dispatched).hasSize(3);   // 같은 응답의 c3까지
        assertThat(saved.getLast().role()).isEqualTo(Role.ASSISTANT);
        assertThat(saved.getLast().text()).isEqualTo("stop_when 일치: DONE");
    }

    @Test
    void 정해진_호출은_모델_없이_차례로_실행하고_호출마다_assistant와_tool을_남김() {
        List<AgentMessage> history = history();
        AgentLoop.FixedRun run = loop.runFixed(List.of(shell("cmd1", "a"), shell("cmd2", "b")), true, history, cb);

        assertThat(run).isEqualTo(new AgentLoop.FixedRun(2, 2, 0, null, null));
        assertThat(run.summary()).isEqualTo("명령 2개 중 2개 실행, 실패 0.");
        assertThat(fake.invocations()).isEmpty();
        assertThat(saved).extracting(AgentMessage::role)
                .containsExactly(Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.TOOL);
        assertThat(saved.get(0).toolCalls()).containsExactly(shell("cmd1", "a"));
        assertThat(history).hasSize(5);
    }

    @Test
    void 정해진_호출은_실패하면_멈추고_stopOnError가_아니면_계속() {
        results = Map.of("{\"command\":\"b\"}", "{\"exit_code\":1,\"stdout\":\"\",\"stderr\":\"x\"}",
                "{\"command\":\"c\"}", "{\"error\":\"SYNTAX_ERROR\",\"message\":\"구문 오류\"}");
        List<ToolCallRequest> calls = List.of(shell("cmd1", "a"), shell("cmd2", "b"), shell("cmd3", "c"));

        AgentLoop.FixedRun stopped = loop.runFixed(calls, true, history(), cb);
        assertThat(stopped).isEqualTo(new AgentLoop.FixedRun(3, 2, 1, null, "#2(exit code 1)"));
        assertThat(stopped.summary()).isEqualTo("명령 3개 중 2개 실행, 실패 1. #2(exit code 1)에서 멈췄습니다.");
        assertThat(dispatched).hasSize(2);

        AgentLoop.FixedRun all = loop.runFixed(calls, false, history(), cb);
        assertThat(all).isEqualTo(new AgentLoop.FixedRun(3, 3, 2, null, null));
    }

    @Test
    void 정해진_호출도_끝_조건이_맞으면_남은_호출을_실행하지_않음() {
        results = Map.of("{\"command\":\"b\"}", "{\"exit_code\":0,\"stdout\":\"DONE\",\"stderr\":\"\"}");

        AgentLoop.FixedRun run = loop.runFixed(List.of(shell("cmd1", "a"), shell("cmd2", "b"), shell("cmd3", "c")),
                true, history(), cb);

        assertThat(run).isEqualTo(new AgentLoop.FixedRun(3, 2, 0, "stop_when 일치: DONE", null));
        assertThat(run.summary()).isEqualTo("명령 3개 중 2개 실행, 실패 0. stop_when 일치: DONE");
        assertThat(dispatched).hasSize(2);
    }

    @Test
    void 생각을_끈_사양은_도구와_함께_생각_없이_부르고_켠_사양은_그대로() {
        fake.reply(ModelReply.toolCalls(shell("c1", "a"))).reply(ModelReply.text("끝"));
        loop.run(new LoopSpec("local", "sys", tools, 10, true, false, false), history(), cb);

        assertThat(fake.invocations()).hasSize(2).allSatisfy(i -> {
            assertThat(i.thinking()).isFalse();
            assertThat(i.tools()).isEqualTo(tools);
        });

        fake.reset();
        fake.reply(ModelReply.text("끝"));
        loop.run(new LoopSpec("local", "sys", tools, 10), history(), cb);
        assertThat(fake.invocations()).singleElement().satisfies(i -> assertThat(i.thinking()).isTrue());
    }

    @Test
    void 긴_도구_결과는_앞과_뒤를_남김() {
        String result = "a".repeat(props.tools().maxOutputChars()) + "END";

        String cut = loop.truncate(result);

        assertThat(cut).startsWith("aaa").endsWith("aEND").contains("[truncated 3 chars]");
        assertThat(cut.replace("\n...[truncated 3 chars]\n", "")).hasSize(props.tools().maxOutputChars());
    }
}
