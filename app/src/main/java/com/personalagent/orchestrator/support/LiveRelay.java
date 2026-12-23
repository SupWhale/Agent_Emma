package com.personalagent.orchestrator.support;

import java.time.Duration;
import java.util.function.Supplier;

import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.support.ToolCallMarkupStream;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.ws.service.WsSender;

/**
 * 요청 1건 동안 모델 호출 진행을 웹·CLI로 보낸다 (설계서 model-streaming-design.md 4.7·4.9).
 * agent.status의 detail은 1초에 1번 이하(단계가 바뀌면 바로), chat.delta는 받겠다고 한 클라이언트에만 100ms마다 모아 보낸다.
 * 모델 호출(시도)마다 draft_id가 바뀌고, 도구 호출 문법은 걸러낸다.
 */
public final class LiveRelay {

    static final Duration STATUS_INTERVAL = Duration.ofSeconds(1);
    static final long DELTA_INTERVAL_NANOS = Duration.ofMillis(100).toNanos();

    private final WsSender wsSender;
    private final Supplier<String> target;
    private final boolean deltas;
    private final String statusPrefix;
    private final ProgressThrottle throttle = new ProgressThrottle(STATUS_INTERVAL);
    private final StringBuilder buffer = new StringBuilder();
    private int draftId;
    private ToolCallMarkupStream filter;
    private long lastFlush;

    /**
     * @param deltas       chat.delta를 보낼지 (클라이언트가 features로 선언)
     * @param statusPrefix 상태 문구 앞에 붙일 말 (워커면 "worker_x: ")
     */
    public LiveRelay(WsSender wsSender, String sessionId, boolean deltas, String statusPrefix) {
        this(wsSender, () -> sessionId, deltas, statusPrefix);
    }

    /** 보낼 연결을 보낼 때마다 정한다 (작업 호스트는 재연결하면 연결이 바뀜). */
    public LiveRelay(WsSender wsSender, Supplier<String> target, boolean deltas, String statusPrefix) {
        this.wsSender = wsSender;
        this.target = target;
        this.deltas = deltas;
        this.statusPrefix = statusPrefix == null ? "" : statusPrefix;
    }

    /** 진행 알림. PROMPT(새 호출·재시도)면 새 임시 답변을 시작한다. */
    public synchronized void progress(ModelProgress p) {
        if (p.phase() == ModelProgress.Phase.PROMPT) {
            draftId++;
            filter = new ToolCallMarkupStream();
            buffer.setLength(0);
            lastFlush = 0;
        } else if (p.phase() != ModelProgress.Phase.TEXT) {
            flush();
        }
        String text = ProgressThrottle.statusText(p);
        if (text != null && throttle.shouldSend(p)) {
            wsSender.status(target.get(), AgentStatus.THINKING, statusPrefix + text);
        }
    }

    /** 답변 조각. */
    public synchronized void text(String delta) {
        if (!deltas || filter == null) {
            return;
        }
        buffer.append(filter.accept(delta));
        if (System.nanoTime() - lastFlush >= DELTA_INTERVAL_NANOS) {
            flush();
        }
    }

    private void flush() {
        if (deltas && !buffer.isEmpty()) {
            wsSender.delta(target.get(), draftId, buffer.toString());
            buffer.setLength(0);
        }
        lastFlush = System.nanoTime();
    }
}
