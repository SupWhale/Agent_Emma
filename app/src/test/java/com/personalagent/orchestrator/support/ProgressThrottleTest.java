package com.personalagent.orchestrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.personalagent.model.dto.ModelProgress.Phase;
import com.personalagent.model.dto.ModelProgress;

class ProgressThrottleTest {

    static final long SEC = Duration.ofSeconds(1).toNanos();

    @Test
    void P1_같은_단계는_간격마다_한_번_단계나_도구가_바뀌면_바로() {
        ProgressThrottle t = new ProgressThrottle(Duration.ofSeconds(1));
        assertThat(t.shouldSend(new ModelProgress(Phase.TEXT, null, 1), 0)).isTrue();
        assertThat(t.shouldSend(new ModelProgress(Phase.TEXT, null, 2), SEC / 2)).isFalse();
        assertThat(t.shouldSend(new ModelProgress(Phase.TEXT, null, 3), SEC)).isTrue();
        assertThat(t.shouldSend(new ModelProgress(Phase.TOOL_CALL, null, 4), SEC + 1)).isTrue();
        assertThat(t.shouldSend(new ModelProgress(Phase.TOOL_CALL, "file_write", 5), SEC + 2)).isTrue();
        assertThat(t.shouldSend(new ModelProgress(Phase.TOOL_CALL, "file_write", 6), SEC + 3)).isFalse();
    }

    @Test
    void P2_단계별_문구() {
        assertThat(ProgressThrottle.statusText(ModelProgress.of(Phase.WAITING))).isEqualTo("모델 대기 중 (다른 요청 처리 중)");
        assertThat(ProgressThrottle.statusText(ModelProgress.of(Phase.PROMPT))).isEqualTo("입력 읽는 중");
        assertThat(ProgressThrottle.statusText(new ModelProgress(Phase.REASONING, null, 1234))).isEqualTo("생각 정리 중 · 1,234자");
        assertThat(ProgressThrottle.statusText(new ModelProgress(Phase.TEXT, null, 1234))).isEqualTo("답변 작성 중 · 1,234자");
        assertThat(ProgressThrottle.statusText(new ModelProgress(Phase.TOOL_CALL, "file_write", 8200)))
                .isEqualTo("file_write 준비 중 · 8,200자");
        assertThat(ProgressThrottle.statusText(ModelProgress.of(Phase.DONE))).isNull();
    }
}
