package com.personalagent.orchestrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.personalagent.model.dto.ModelProgress.Phase;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.ws.service.WsSender;

class LiveRelayTest {

    /** 보낸 메시지를 기록하는 WsSender. */
    static class RecordingSender extends WsSender {
        final List<String> statuses = new ArrayList<>();
        final List<String> deltas = new ArrayList<>();

        RecordingSender() {
            super(null, null);
        }

        @Override
        public void status(String sessionId, AgentStatus status, String detail) {
            statuses.add(status + ":" + detail);
        }

        @Override
        public void delta(String sessionId, int draftId, String text) {
            deltas.add(draftId + ":" + text);
        }
    }

    final RecordingSender sender = new RecordingSender();

    @Test
    void 조각은_모아서_보내고_호출마다_draft_id가_바뀌며_도구_문법은_거름() throws Exception {
        LiveRelay relay = new LiveRelay(sender, "s", true, "");
        relay.progress(ModelProgress.of(Phase.PROMPT));
        relay.text("안녕");                       // 첫 조각은 바로
        relay.text("하세요 <|tool_call>x");        // 100ms 안: 모음
        relay.text("<tool_call|>!");
        relay.progress(new ModelProgress(Phase.DONE, null, 10));   // 남은 것 보냄
        relay.progress(ModelProgress.of(Phase.PROMPT));
        relay.text("두 번째");

        assertThat(sender.deltas).containsExactly("1:안녕", "1:하세요 !", "2:두 번째");
    }

    @Test
    void chat_delta를_원하지_않으면_상태만_보냄() {
        LiveRelay relay = new LiveRelay(sender, "s", false, "worker_file: ");
        relay.progress(ModelProgress.of(Phase.PROMPT));
        relay.text("숨김");
        relay.progress(new ModelProgress(Phase.TEXT, null, 2));
        relay.progress(new ModelProgress(Phase.TEXT, null, 4));   // 1초 안: 보내지 않음

        assertThat(sender.deltas).isEmpty();
        assertThat(sender.statuses).containsExactly("THINKING:worker_file: 입력 읽는 중",
                "THINKING:worker_file: 답변 작성 중 · 2자");
    }
}
