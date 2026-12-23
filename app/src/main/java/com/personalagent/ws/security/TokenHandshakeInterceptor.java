package com.personalagent.ws.security;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import com.personalagent.config.AgentProperties;

/** 쿼리 파라미터 token을 설정 토큰과 상수 시간 비교한다. 불일치 시 401로 핸드셰이크를 거부한다. */
@Component
public class TokenHandshakeInterceptor implements HandshakeInterceptor {

    /** 인증된 사용자 ID를 담는 WebSocket 세션 속성 이름. */
    public static final String ATTR_USER_ID = "agent.userId";

    private static final Logger log = LoggerFactory.getLogger(TokenHandshakeInterceptor.class);

    private final byte[] expected;
    private final String userId;

    public TokenHandshakeInterceptor(AgentProperties props) {
        this.expected = props.auth().token().getBytes(StandardCharsets.UTF_8);
        this.userId = props.auth().userId();
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String raw = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams().getFirst("token");
        String token = raw == null ? "" : URLDecoder.decode(raw, StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, token.getBytes(StandardCharsets.UTF_8))) {
            log.warn("websocket handshake rejected: invalid token from {}", request.getRemoteAddress());
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        attributes.put(ATTR_USER_ID, userId);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
