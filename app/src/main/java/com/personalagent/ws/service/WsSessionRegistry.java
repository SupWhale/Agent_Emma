package com.personalagent.ws.service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

/** 채팅 sessionId ↔ WebSocketSession 매핑. WebSocket 연결 1개당 채팅 세션 1개. */
@Component
public class WsSessionRegistry {

    private final Map<String, WebSocketSession> bySessionId = new ConcurrentHashMap<>();
    private final Map<String, String> sessionIdByWsId = new ConcurrentHashMap<>();
    /** 채팅 세션 → 대화 (작업 호스트 연결은 없음). 요청 없이 보내는 알림의 대상을 찾는다. */
    private final Map<String, Long> chatBySessionId = new ConcurrentHashMap<>();

    /** 매핑 등록. ws는 ConcurrentWebSocketSessionDecorator로 감싼 세션이어야 한다. */
    public void register(String sessionId, WebSocketSession ws) {
        bySessionId.put(sessionId, ws);
        sessionIdByWsId.put(ws.getId(), sessionId);
    }

    /** 대화를 연 채팅 세션 등록. */
    public void register(String sessionId, WebSocketSession ws, Long chatId) {
        register(sessionId, ws);
        chatBySessionId.put(sessionId, chatId);
    }

    /** 연결 종료 시 매핑 제거. 제거된 sessionId를 반환한다. */
    public Optional<String> unregister(WebSocketSession ws) {
        String sessionId = sessionIdByWsId.remove(ws.getId());
        if (sessionId != null) {
            bySessionId.remove(sessionId);
            chatBySessionId.remove(sessionId);
        }
        return Optional.ofNullable(sessionId);
    }

    /** 그 대화를 열고 있는 채팅 세션. */
    public List<String> sessionsOf(Long chatId) {
        return chatBySessionId.entrySet().stream().filter(e -> e.getValue().equals(chatId)).map(Map.Entry::getKey)
                .toList();
    }

    /** WebSocket 연결에 매핑된 채팅 sessionId. */
    public Optional<String> sessionIdOf(WebSocketSession ws) {
        return Optional.ofNullable(sessionIdByWsId.get(ws.getId()));
    }

    /** 채팅 sessionId의 WebSocket 연결. */
    public Optional<WebSocketSession> find(String sessionId) {
        return Optional.ofNullable(bySessionId.get(sessionId));
    }

    /** 연결이 살아 있는지 여부. */
    public boolean isConnected(String sessionId) {
        WebSocketSession ws = bySessionId.get(sessionId);
        return ws != null && ws.isOpen();
    }
}
