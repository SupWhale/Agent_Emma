package com.personalagent.mcp.service;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 서버 메모리에 있는 MCP 작업(대기·실행 중). 끝난 작업은 Redis에만 남는다.
 * McpTaskService와 McpApprovalGateway가 함께 쓰며, 둘이 서로 의존하지 않게 하는 역할도 한다.
 */
@Component
public class McpTaskRegistry {

    /** MCP 작업의 세션 id: "mcp-{task_id}". */
    static final String SESSION_PREFIX = "mcp-";

    private final Map<String, McpTask> tasks = new ConcurrentHashMap<>();

    static String sessionId(String taskId) {
        return SESSION_PREFIX + taskId;
    }

    void add(McpTask task) {
        tasks.put(task.taskId(), task);
    }

    void remove(String taskId) {
        tasks.remove(taskId);
    }

    Optional<McpTask> find(String taskId) {
        return Optional.ofNullable(tasks.get(taskId));
    }

    Optional<McpTask> findBySession(String sessionId) {
        if (sessionId == null || !sessionId.startsWith(SESSION_PREFIX)) {
            return Optional.empty();
        }
        return find(sessionId.substring(SESSION_PREFIX.length()));
    }
}
