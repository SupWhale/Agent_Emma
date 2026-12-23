package com.personalagent.ws.service;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import com.personalagent.common.exception.ErrorCode;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.ws.protocol.AgentStatusMessage;
import com.personalagent.ws.protocol.ApprovalRequestMessage;
import com.personalagent.ws.protocol.ChatDeltaMessage;
import com.personalagent.ws.protocol.ChatHistoryResultMessage;
import com.personalagent.ws.protocol.ChatListResultMessage;
import com.personalagent.ws.protocol.ChatNoticeMessage;
import com.personalagent.ws.protocol.ChatReplyMessage;
import com.personalagent.ws.protocol.ErrorMessage;
import com.personalagent.ws.protocol.HostRegisteredMessage;
import com.personalagent.ws.protocol.HostTaskMessage;
import com.personalagent.ws.protocol.SessionStartedMessage;
import com.personalagent.ws.protocol.ToolActivityMessage;
import com.personalagent.ws.protocol.ToolCancelMessage;
import com.personalagent.ws.protocol.ToolCheckMessage;
import com.personalagent.ws.protocol.ToolExecuteMessage;
import com.personalagent.ws.support.ToolActivity;

import tools.jackson.databind.ObjectMapper;

/**
 * 서버 → 클라이언트 메시지 전송. 대상이 없거나 닫혀 있으면 전송하지 않고,
 * 전송 오류는 로그만 남기고 호출자에게 전파하지 않는다. 보내는 스레드가 인터럽트되어 있거나 도중에 인터럽트되어도
 * 전송은 끝까지 하고, 인터럽트 상태는 호출자에게 그대로 남긴다.
 */
@Component
public class WsSender {

    private static final Logger log = LoggerFactory.getLogger(WsSender.class);

    private final WsSessionRegistry registry;
    private final ObjectMapper objectMapper;
    /** 실제 전송 스레드. 요청 취소로 인터럽트되지 않는다. */
    private final ExecutorService sendExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public WsSender(WsSessionRegistry registry, ObjectMapper objectMapper) {
        this.registry = registry;
        this.objectMapper = objectMapper;
    }

    /** {@code session.started}. */
    public void sessionStarted(String sessionId, Long chatId, String model, List<String> clientTools,
                               SessionStartedMessage.Limits limits, List<String> features) {
        send(sessionId, new SessionStartedMessage(sessionId, chatId, model, clientTools, limits, features));
    }

    /** {@code tool.execute}. preApproved면 pre_approved: true를 넣는다. */
    public void toolExecute(String sessionId, String executionId, String toolName, String arguments,
                            boolean dangerous, long timeoutSec, boolean preApproved) {
        send(sessionId, new ToolExecuteMessage(executionId, toolName, arguments, dangerous, timeoutSec,
                preApproved ? Boolean.TRUE : null));
    }

    /** {@code host.registered} (등록 응답은 매핑 직후 연결로 보냄). */
    public void hostRegistered(String sessionId, HostRegisteredMessage message) {
        send(sessionId, message);
    }

    /** {@code host.task}. */
    public void hostTask(String sessionId, HostTaskMessage message) {
        send(sessionId, message);
    }

    /** {@code tool.check} (작업 호스트에 위험 도구 미리 확인 요청). */
    public void toolCheck(String sessionId, String checkId, String toolName, String arguments) {
        send(sessionId, new ToolCheckMessage(checkId, toolName, arguments));
    }

    /** {@code tool.cancel}. */
    public void toolCancel(String sessionId, String executionId) {
        send(sessionId, new ToolCancelMessage(executionId));
    }

    /** {@code tool.activity}. */
    public void toolActivity(String sessionId, String toolName, String arguments) {
        send(sessionId, new ToolActivityMessage(toolName, arguments));
    }

    /** {@code agent.status}. */
    public void status(String sessionId, AgentStatus status, String detail) {
        send(sessionId, new AgentStatusMessage(status.name(), detail));
    }

    /** {@code chat.delta}. */
    public void delta(String sessionId, int draftId, String text) {
        send(sessionId, new ChatDeltaMessage(draftId, text));
    }

    /** {@code tool.approval_request}. */
    public void approvalRequest(String sessionId, String approvalId, String toolName, String arguments,
                                long timeoutSec, List<String> warnings) {
        send(sessionId, new ApprovalRequestMessage(approvalId, toolName, arguments, timeoutSec, warnings));
    }

    /** {@code chat.reply} (이번 요청의 실제 도구 실행 결과 포함). */
    public void reply(String sessionId, Long chatId, String text, ToolActivity activity) {
        send(sessionId, new ChatReplyMessage(chatId, text, activity.toolCount(), activity.changes(),
                activity.failures()));
    }

    /** {@code chat.notice}: 요청 없이 생긴 알림. */
    public void notice(String sessionId, ChatNoticeMessage message) {
        send(sessionId, message);
    }

    /** {@code error} (기본 메시지). */
    public void error(String sessionId, ErrorCode code) {
        error(sessionId, code, code.defaultMessage());
    }

    /** {@code error}. */
    public void error(String sessionId, ErrorCode code, String message) {
        send(sessionId, new ErrorMessage(code.name(), message));
    }

    /** {@code chat.list.result} (세션 시작 전에도 보낼 수 있도록 연결로 직접 전송). */
    public void chatList(WebSocketSession ws, ChatListResultMessage result) {
        sendTo(ws, result);
    }

    /** {@code chat.history.result}. */
    public void chatHistory(WebSocketSession ws, ChatHistoryResultMessage result) {
        sendTo(ws, result);
    }

    /** 세션 매핑 전의 연결로 {@code error} 전송. */
    public void error(WebSocketSession ws, ErrorCode code, String message) {
        sendTo(ws, new ErrorMessage(code.name(), message));
    }

    private void send(String sessionId, Object payload) {
        WebSocketSession ws = registry.find(sessionId).orElse(null);
        if (ws == null) {
            log.debug("skip send: no connection for session {}", sessionId);
            return;
        }
        sendTo(ws, payload);
    }

    private void sendTo(WebSocketSession ws, Object payload) {
        if (!ws.isOpen()) {
            log.debug("skip send: connection closed {}", ws.getId());
            return;
        }
        TextMessage message;
        try {
            message = new TextMessage(objectMapper.writeValueAsString(payload));
        } catch (RuntimeException e) {
            log.warn("send failed to {}: {}", ws.getId(), e.toString());
            return;
        }
        // 요청 취소는 에이전트 스레드를 인터럽트한다. Tomcat은 인터럽트된 스레드의 블로킹 전송을 실패시키고 연결을 닫으므로
        // (sendInterrupt), 실제 전송은 인터럽트되지 않는 스레드에서 하고 끝날 때까지 기다린다. 기다리므로 보내는 순서는 그대로다.
        // 전송 시간은 ConcurrentWebSocketSessionDecorator의 제한 시간으로 끝이 있다
        Future<?> sent = sendExecutor.submit(() -> {
            ws.sendMessage(message);
            return null;
        });
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    sent.get();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    log.warn("send failed to {}: {}", ws.getId(), e.getCause().toString());
                    return;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @PreDestroy
    void shutdown() {
        sendExecutor.shutdownNow();
    }
}
