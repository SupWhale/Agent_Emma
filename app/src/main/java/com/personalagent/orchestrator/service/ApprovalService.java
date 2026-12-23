package com.personalagent.orchestrator.service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.stereotype.Service;

import com.personalagent.config.AgentProperties;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.ToolApprover;
import com.personalagent.orchestrator.dto.ApprovalDecision;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.tool.dto.ToolPreview;
import com.personalagent.ws.service.WsSender;
import com.personalagent.ws.service.WsSessionRegistry;

/** 위험 도구 실행 전 사용자 승인 요청과 대기 (웹·CLI 세션, WebSocket). */
@Service
public class ApprovalService implements ToolApprover {

    /** 거절·시간 초과·미연결이면 모델에 전달하는 이유. */
    static final String REJECT_REASON = "사용자가 승인하지 않아(거절 또는 승인 대기 시간 초과)";

    private record Pending(String sessionId, CompletableFuture<Boolean> future) {}

    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final WsSessionRegistry registry;
    private final WsSender wsSender;
    private final Duration timeout;

    public ApprovalService(WsSessionRegistry registry, WsSender wsSender, AgentProperties props) {
        this.registry = registry;
        this.wsSender = wsSender;
        this.timeout = props.approval().timeout();
    }

    @Override
    public ApprovalDecision requestAndWait(SessionContext session, ToolCallRequest call) {
        return requestAndWait(session, call, null);
    }

    /** 미리 확인한 경고(위험 명령, 지워지는 줄 등)를 승인 요청에 함께 보낸다. */
    @Override
    public ApprovalDecision requestAndWait(SessionContext session, ToolCallRequest call, ToolPreview preview) {
        return requestAndWait(session.sessionId(), call, preview == null ? List.of() : preview.warnings())
                ? ApprovalDecision.approve() : ApprovalDecision.reject(REJECT_REASON);
    }

    /** 승인 요청을 보내고 응답을 기다린다. 미연결, 타임아웃, 인터럽트, 거절이면 false. */
    public boolean requestAndWait(String sessionId, ToolCallRequest call) {
        return requestAndWait(sessionId, call, List.of());
    }

    private boolean requestAndWait(String sessionId, ToolCallRequest call, List<String> warnings) {
        if (!registry.isConnected(sessionId)) {
            return false;
        }
        String approvalId = UUID.randomUUID().toString();
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        pending.put(approvalId, new Pending(sessionId, future));
        try {
            wsSender.approvalRequest(sessionId, approvalId, call.name(), call.argumentsJson(), timeout.toSeconds(),
                    warnings);
            return Boolean.TRUE.equals(future.get(timeout.toMillis(), TimeUnit.MILLISECONDS));
        } catch (TimeoutException | ExecutionException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pending.remove(approvalId);
        }
    }

    /** 승인 응답 처리. 다른 세션의 approvalId이거나 이미 처리된 경우 무시한다. */
    public void complete(String sessionId, String approvalId, boolean approved) {
        if (approvalId == null) {
            return;
        }
        Pending p = pending.get(approvalId);
        if (p != null && p.sessionId().equals(sessionId)) {
            p.future().complete(approved);
        }
    }

    /** 세션의 대기 중인 승인을 모두 거절 처리한다 (연결 종료 시). */
    public void rejectAll(String sessionId) {
        pending.values().stream()
                .filter(p -> p.sessionId().equals(sessionId))
                .forEach(p -> p.future().complete(false));
    }
}
