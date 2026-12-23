package com.personalagent.mcp.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.filter.OncePerRequestFilter;

import com.personalagent.config.AgentProperties;

/**
 * /mcp 인증 (설계서 4.2). 토큰 미설정이면 MCP 비활성(401), Origin 헤더가 허용 목록에 없으면 403(DNS rebinding 방지),
 * Authorization: Bearer 토큰이 없거나 다르면 401. 토큰은 상수 시간으로 비교하고, 쿼리 파라미터 토큰은 받지 않으며 로그에 남기지 않는다.
 */
public class McpAuthFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";

    private final byte[] token;
    private final Set<String> allowedOrigins;

    public McpAuthFilter(AgentProperties.Mcp config) {
        this.token = config.token().getBytes(StandardCharsets.UTF_8);
        this.allowedOrigins = Set.copyOf(config.allowedOrigins());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (token.length == 0) {
            reject(response, HttpServletResponse.SC_UNAUTHORIZED, "MCP가 비활성 상태입니다 (서버에 MCP_ACCESS_TOKEN이 설정되지 않음)");
            return;
        }
        String origin = request.getHeader("Origin");
        if (origin != null && !allowedOrigins.contains(origin)) {
            reject(response, HttpServletResponse.SC_FORBIDDEN, "허용되지 않은 Origin입니다");
            return;
        }
        if (!authorized(request.getHeader("Authorization"))) {
            response.setHeader("WWW-Authenticate", "Bearer");
            reject(response, HttpServletResponse.SC_UNAUTHORIZED, "MCP 토큰이 없거나 맞지 않습니다");
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean authorized(String header) {
        if (header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return false;
        }
        byte[] given = header.substring(BEARER.length()).strip().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(token, given);
    }

    private static void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write(message);
    }
}
