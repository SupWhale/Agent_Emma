package com.personalagent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import com.personalagent.ws.handler.AgentWebSocketHandler;
import com.personalagent.ws.security.TokenHandshakeInterceptor;

/** Raw WebSocket 엔드포인트 {@code /ws/agent} 등록. */
@Configuration(proxyBeanMethods = false)
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private static final int MAX_MESSAGE_BYTES = 1024 * 1024;

    private final AgentWebSocketHandler handler;
    private final TokenHandshakeInterceptor tokenInterceptor;

    public WebSocketConfig(AgentWebSocketHandler handler, TokenHandshakeInterceptor tokenInterceptor) {
        this.handler = handler;
        this.tokenInterceptor = tokenInterceptor;
    }

    /**
     * 인증은 토큰으로 하므로 Origin 검사는 하지 않는다.
     * (nginx가 Host를 포트 없이 전달하면 같은 출처 검사가 실패하기 때문)
     */
    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/agent")
                .addInterceptors(tokenInterceptor)
                .setAllowedOriginPatterns("*");
    }

    /** 수신 메시지 최대 크기. */
    @Bean
    public ServletServerContainerFactoryBean webSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(MAX_MESSAGE_BYTES);
        return container;
    }
}
