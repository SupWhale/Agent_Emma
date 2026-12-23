package com.personalagent.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.personalagent.TestProps;
import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.FakeModelStrategy;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.exception.ModelOutputLimitException;
import com.personalagent.model.service.ModelRouter;
import com.personalagent.orchestrator.LoopCallbacks;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.orchestrator.dto.LoopResult;
import com.personalagent.orchestrator.dto.LoopSpec;
import com.personalagent.tool.client.service.ClientToolCatalog;
import com.personalagent.tool.service.ChangeTools;
import com.personalagent.tool.service.ToolRegistry;

/** 응답이 출력 한도를 넘을 때 (설계서 model-streaming-design.md 4.6, L5·L6). */
class AgentLoopOutputLimitTest {

    final AgentProperties props = TestProps.create(Path.of("."));
    final FakeModelStrategy fake = new FakeModelStrategy("local");
    final AgentLoop loop = new AgentLoop(new ModelRouter(List.of(fake), 0, Duration.ofMillis(1)),
            new ContextFitter(props),
            new ChangeTools(new ToolRegistry(List.of()), new ClientToolCatalog(props)), props);
    final LoopSpec spec = new LoopSpec("local", "sys", List.of(), 5);
    final List<AgentMessage> saved = new ArrayList<>();
    final LoopCallbacks cb = new LoopCallbacks() {
        public void onMessage(AgentMessage message) { saved.add(message); }
        public String dispatch(ToolCallRequest call) { return "ok"; }
        public void onStatus(AgentStatus status, String detail) {}
    };

    static List<AgentMessage> history() {
        return new ArrayList<>(List.of(AgentMessage.user("큰 파일 만들어")));
    }

    @Test
    void L5_한_번_넘으면_잘린_응답은_버리고_나눠서_하라고_되물은_뒤_계속() {
        fake.reply(() -> { throw new ModelOutputLimitException(8192); })
                .reply(ModelReply.text("나눠서 만들었습니다"));
        List<AgentMessage> history = history();

        LoopResult result = loop.run(spec, history, cb);

        assertThat(result.text()).isEqualTo("나눠서 만들었습니다");
        List<AgentMessage> second = fake.invocations().get(1).history();
        assertThat(second.getLast().role()).isEqualTo(Role.USER);
        assertThat(second.getLast().text()).contains("출력 한도(약 8192토큰)").contains("나눠");
        // 되묻는 말은 저장하지 않고, 저장된 것은 최종 답변뿐
        assertThat(saved).extracting(AgentMessage::text).containsExactly("나눠서 만들었습니다");
    }

    @Test
    void L6_두_번_넘으면_MODEL_OUTPUT_LIMIT() {
        fake.otherwise(() -> { throw new ModelOutputLimitException(8192); });

        assertThatThrownBy(() -> loop.run(spec, history(), cb))
                .isInstanceOf(AgentException.class)
                .extracting(e -> ((AgentException) e).code())
                .isEqualTo(ErrorCode.MODEL_OUTPUT_LIMIT);
        assertThat(fake.invocations()).hasSize(2);
        assertThat(saved).isEmpty();
    }
}
