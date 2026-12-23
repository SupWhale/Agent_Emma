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
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.model.service.ModelRouter;
import com.personalagent.orchestrator.LoopCallbacks;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.orchestrator.dto.LoopSpec;
import com.personalagent.orchestrator.support.CodeAnswerDetector;
import com.personalagent.tool.client.service.ClientToolCatalog;
import com.personalagent.tool.service.ChangeTools;
import com.personalagent.tool.service.ToolRegistry;

/** 대화형 pa에서 코드를 답에만 적고 파일에 쓰지 않은 답 되묻기 (docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-2). */
class AgentLoopCodeAnswerTest {

    final AgentProperties props = TestProps.create(Path.of("."));
    final FakeModelStrategy fake = new FakeModelStrategy("local");
    final AgentLoop loop = new AgentLoop(new ModelRouter(List.of(fake), 0, Duration.ofMillis(1)),
            new ContextFitter(props),
            new ChangeTools(new ToolRegistry(List.of()), new ClientToolCatalog(props)), props);
    final List<ToolDefinition> tools = List.of(new ToolDefinition("file_read", "읽기", "{\"type\":\"object\"}"),
            new ToolDefinition("file_write", "쓰기", "{\"type\":\"object\"}"));
    final List<AgentMessage> saved = new ArrayList<>();
    /** 도구 결과. 없으면 빈 객체. */
    String toolResult = "{}";

    final LoopCallbacks cb = new LoopCallbacks() {
        public void onMessage(AgentMessage message) { saved.add(message); }
        public String dispatch(ToolCallRequest call) { return toolResult; }
        public void onStatus(AgentStatus status, String detail) {}
    };

    static List<AgentMessage> history() {
        return new ArrayList<>(List.of(AgentMessage.user("controller.js 만들어")));
    }

    static String code(int lines) {
        return "controller.js입니다.\n\n```js\n" + "x();\n".repeat(lines) + "```";
    }

    @Test
    void 코드_블록만_보여_준_답은_한_번_되묻고_그_답과_되묻는_말은_저장하지_않음() {
        LoopSpec cli = new LoopSpec("local", "sys", tools, 10, false, true);
        fake.reply(ModelReply.text(code(12))).reply(ModelReply.text("예시 코드만 보여 드린 것입니다."));

        assertThat(loop.run(cli, history(), cb).text()).isEqualTo("예시 코드만 보여 드린 것입니다.");
        assertThat(fake.invocations().get(1).history().getLast().text()).isEqualTo(CodeAnswerDetector.NUDGE);
        assertThat(saved).extracting(AgentMessage::text).doesNotContain(code(12), CodeAnswerDetector.NUDGE);

        // 두 번째로 코드만 보여 주면 그대로 끝낸다 (요청당 한 번)
        fake.reset();
        fake.reply(ModelReply.text(code(12))).reply(ModelReply.text(code(12)));
        assertThat(loop.run(cli, history(), cb).text()).isEqualTo(code(12));
        assertThat(fake.invocations()).hasSize(2);
    }

    @Test
    void 웹_MCP_짧은_인용_이번_요청에서_파일을_쓴_답은_되묻지_않음() {
        LoopSpec cli = new LoopSpec("local", "sys", tools, 10, false, true);
        fake.reply(ModelReply.text(code(12)));
        assertThat(loop.run(new LoopSpec("local", "sys", tools, 10), history(), cb).text()).isEqualTo(code(12));
        fake.reply(ModelReply.text(code(3)));
        assertThat(loop.run(cli, history(), cb).text()).isEqualTo(code(3));
        toolResult = "{\"written_bytes\":12}";
        fake.reply(ModelReply.toolCalls(new ToolCallRequest("w1", "file_write", "{\"path\":\"a.js\",\"content\":\"x\"}")))
                .reply(ModelReply.text(code(12)));
        assertThat(loop.run(cli, history(), cb).text()).isEqualTo(code(12));
        assertThat(fake.invocations()).hasSize(4);
    }
}
