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
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.exception.ContextExceededException;
import com.personalagent.model.service.ModelRouter;
import com.personalagent.orchestrator.LoopCallbacks;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.orchestrator.dto.LoopResult;
import com.personalagent.orchestrator.dto.LoopSpec;
import com.personalagent.tool.client.service.ClientToolCatalog;
import com.personalagent.tool.service.ChangeTools;
import com.personalagent.tool.service.ToolRegistry;

/** 모델 서버가 컨텍스트 초과로 거부할 때의 재시도. */
class AgentLoopContextTest {

    final AgentProperties props = TestProps.create(Path.of("."));
    final FakeModelStrategy fake = new FakeModelStrategy("local");
    final AgentLoop loop = new AgentLoop(new ModelRouter(List.of(fake), 0, Duration.ofMillis(1)),
            new ContextFitter(props),
            new ChangeTools(new ToolRegistry(List.of()), new ClientToolCatalog(props)), props);
    final LoopSpec spec = new LoopSpec("local", "sys", List.of(), 5);

    static final LoopCallbacks NOOP = new LoopCallbacks() {
        public void onMessage(AgentMessage message) {}
        public String dispatch(ToolCallRequest call) { return "ok"; }
        public void onStatus(AgentStatus status, String detail) {}
    };

    static List<AgentMessage> history() {
        List<AgentMessage> h = new ArrayList<>(ContextFitterTest.turns(5));   // 약 12000토큰
        h.add(AgentMessage.user("이번 질문"));
        return h;
    }

    @Test
    void 초과로_거부되면_더_줄인_이력으로_한_번_재시도() {
        fake.reply(() -> { throw new ContextExceededException("exceeds", null); })
                .reply(ModelReply.text("줄여서 성공"));

        LoopResult result = loop.run(spec, history(), NOOP);

        assertThat(result.text()).isEqualTo("줄여서 성공");
        var first = fake.invocations().get(0).history();
        var second = fake.invocations().get(1).history();
        assertThat(ContextFitter.total(second)).isLessThan(ContextFitter.total(first));
    }

    @Test
    void 재시도도_거부되면_CONTEXT_EXCEEDED() {
        fake.otherwise(() -> { throw new ContextExceededException("exceeds", null); });

        assertThatThrownBy(() -> loop.run(spec, history(), NOOP))
                .isInstanceOf(AgentException.class)
                .extracting(e -> ((AgentException) e).code())
                .isEqualTo(ErrorCode.CONTEXT_EXCEEDED);
        assertThat(fake.invocations()).hasSize(2);
    }
}
