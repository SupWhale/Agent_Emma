package com.personalagent.redis.support;

/** Redis 키 생성 규칙. 키는 이 클래스로만 만든다. */
public final class RedisKeys {

    private RedisKeys() {
    }

    /** 채팅 세션 Hash. */
    public static String session(String sessionId) {
        return "agent:session:" + sessionId;
    }

    /** 워커 호출 Hash. */
    public static String workerCall(String callId) {
        return "agent:worker_call:" + callId;
    }

    /** 오케스트레이터 상태 Hash. */
    public static String orchestrator(String orchestratorId) {
        return "agent:orchestrator:" + orchestratorId;
    }

    /** MCP 작업 Hash. */
    public static String mcpTask(String taskId) {
        return "agent:mcp_task:" + taskId;
    }

    /** MCP 작업의 원래 요청 JSON. 재시작 후 대기 작업을 다시 만들 때 쓴다 (loop-control-design.md 3.1). */
    public static String mcpTaskSpec(String taskId) {
        return "agent:mcp_task_spec:" + taskId;
    }

    /** 대기 중인 MCP 작업 ID 목록 (넣은 순서). */
    public static final String MCP_QUEUE = "agent:mcp_queue";

    /** run_task의 idempotency_key → task_id (loop-control-design.md 3.2). */
    public static String mcpTaskKey(String key) {
        return "agent:mcp_task_key:" + key;
    }

    /** chat_message seq 카운터. */
    public static String chatSeq(Long chatId) {
        return "agent:chat:" + chatId + ":seq";
    }
}
