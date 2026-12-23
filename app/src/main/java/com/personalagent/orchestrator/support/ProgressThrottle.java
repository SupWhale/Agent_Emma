package com.personalagent.orchestrator.support;

import java.time.Duration;
import java.util.Objects;

import com.personalagent.model.dto.ModelProgress;

/** 진행 알림 빈도 제한: 단계나 도구 이름이 바뀌면 바로, 그 밖에는 마지막으로 보낸 뒤 interval이 지났을 때만 보낸다. */
public final class ProgressThrottle {

    private final long intervalNanos;
    private ModelProgress.Phase lastPhase;
    private String lastTool;
    private long lastSent;
    private boolean sent;

    public ProgressThrottle(Duration interval) {
        this.intervalNanos = interval.toNanos();
    }

    /** 이번 진행을 보내야 하면 true (보낸 것으로 기록). */
    public synchronized boolean shouldSend(ModelProgress progress) {
        return shouldSend(progress, System.nanoTime());
    }

    synchronized boolean shouldSend(ModelProgress progress, long now) {
        boolean changed = !sent || progress.phase() != lastPhase || !Objects.equals(progress.toolName(), lastTool);
        if (!changed && now - lastSent < intervalNanos) {
            return false;
        }
        sent = true;
        lastPhase = progress.phase();
        lastTool = progress.toolName();
        lastSent = now;
        return true;
    }

    /** 웹·CLI 상태 줄 문구 (agent.status의 detail). DONE이면 null (보내지 않음). */
    public static String statusText(ModelProgress p) {
        return switch (p.phase()) {
            case WAITING -> "모델 대기 중 (다른 요청 처리 중)";
            case PROMPT -> "입력 읽는 중";
            case REASONING -> "생각 정리 중 · " + chars(p);
            case TEXT -> "답변 작성 중 · " + chars(p);
            case TOOL_CALL -> (p.toolName() == null ? "도구 호출" : p.toolName()) + " 준비 중 · " + chars(p);
            case DONE -> null;
        };
    }

    private static String chars(ModelProgress p) {
        return String.format("%,d자", p.chars());
    }
}
