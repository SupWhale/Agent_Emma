package com.personalagent.chat.dto;

/**
 * 대화 목록 조건. clientType·workspaceKey·query가 null이면 거르지 않는다. limit은 1~100, offset은 0 이상으로 맞춘다.
 * query: 사용자·엠마 메시지 본문에 이 낱말들이 모두 든 대화만 (docs/design/memory-skills-design.md 6장).
 */
public record ChatListQuery(String clientType, String workspaceKey, int limit, int offset, String query) {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;

    public ChatListQuery {
        limit = Math.max(1, Math.min(MAX_LIMIT, limit));
        offset = Math.max(0, offset);
    }

    public ChatListQuery(String clientType, String workspaceKey, int limit, int offset) {
        this(clientType, workspaceKey, limit, offset, null);
    }
}
