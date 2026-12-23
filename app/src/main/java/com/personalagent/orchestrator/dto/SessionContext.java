package com.personalagent.orchestrator.dto;

/**
 * 요청 처리에 필요한 채팅 세션 정보.
 *
 * @param toolFilter 이 세션에서 쓸 도구·worker (MCP run_task의 tools). null이면 모두
 */
public record SessionContext(String sessionId, Long chatId, String userId, String agentId, String model,
                             ClientInfo client, ToolFilter toolFilter) {

    public SessionContext {
        client = client == null ? ClientInfo.web() : client;
    }

    public SessionContext(String sessionId, Long chatId, String userId, String agentId, String model,
                          ClientInfo client) {
        this(sessionId, chatId, userId, agentId, model, client, null);
    }

    /** 이 세션에서 그 도구·worker를 쓸 수 있는지. */
    public boolean allows(String toolName) {
        return toolFilter == null || toolFilter.allows(toolName);
    }

    /** 웹 클라이언트 세션. */
    public SessionContext(String sessionId, Long chatId, String userId, String agentId, String model) {
        this(sessionId, chatId, userId, agentId, model, ClientInfo.web());
    }
}
