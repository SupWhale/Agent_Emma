package com.personalagent.orchestrator.dto;

import java.util.List;

/**
 * 세션을 연 클라이언트 정보.
 *
 * @param type          "web", "cli", "mcp"
 * @param tools         cli가 지원한다고 선언한 로컬 도구 이름 (web은 빈 목록)
 * @param workspaceName cli 작업 디렉터리 이름 (전체 경로 아님)
 * @param workspaceKey  cli 작업 디렉터리 식별 키 (호스트명+실제 경로 해시, 16~64자리 16진수). 없으면 null
 * @param features      클라이언트가 받겠다고 선언한 선택 기능 (예: {@value #FEATURE_CHAT_DELTA})
 * @param host          MCP 작업을 실행할 작업 호스트 이름 (pa host). 그 밖에는 null
 */
public record ClientInfo(String type, String version, List<String> tools,
                         String workspaceName, String os, String shell, String workspaceKey,
                         List<String> features, String host) {

    public static final String WEB = "web";
    public static final String CLI = "cli";
    public static final String MCP = "mcp";

    /** 답변을 만들어지는 대로 받는 기능 ({@code chat.delta}). */
    public static final String FEATURE_CHAT_DELTA = "chat.delta";

    public ClientInfo {
        tools = tools == null ? List.of() : List.copyOf(tools);
        features = features == null ? List.of() : List.copyOf(features);
    }

    /** 선택 기능 없이. */
    public ClientInfo(String type, String version, List<String> tools, String workspaceName, String os, String shell,
                      String workspaceKey) {
        this(type, version, tools, workspaceName, os, shell, workspaceKey, List.of(), null);
    }

    /** 작업 호스트 없이. */
    public ClientInfo(String type, String version, List<String> tools, String workspaceName, String os, String shell,
                      String workspaceKey, List<String> features) {
        this(type, version, tools, workspaceName, os, shell, workspaceKey, features, null);
    }

    /** 웹 클라이언트 (기존 프로토콜). */
    public static ClientInfo web() {
        return web(List.of());
    }

    /** 선택 기능을 선언한 웹 클라이언트. */
    public static ClientInfo web(List<String> features) {
        return new ClientInfo(WEB, null, List.of(), null, null, null, null, features);
    }

    /** MCP로 받은 작업. 도구는 웹과 같이 서버에서 실행한다. */
    public static ClientInfo mcp() {
        return new ClientInfo(MCP, null, List.of(), null, null, null, null);
    }

    /** 작업 호스트에서 실행하는 MCP 작업. tools는 호스트가 선언·채택된 로컬 도구. */
    public static ClientInfo mcpOnHost(String host, List<String> tools, String workspaceName, String os, String shell,
                                       String workspaceKey) {
        return new ClientInfo(MCP, null, tools, workspaceName, os, shell, workspaceKey, List.of(), host);
    }

    /** 작업 호스트에서 실행하는 MCP 작업인지. */
    public boolean targetsHost() {
        return isMcp() && host != null;
    }

    /** {@code chat.delta}를 받는 클라이언트인지. */
    public boolean wantsChatDelta() {
        return features.contains(FEATURE_CHAT_DELTA);
    }

    /** CLI 클라이언트 여부. */
    public boolean isCli() {
        return CLI.equals(type);
    }

    /** MCP 작업 여부. */
    public boolean isMcp() {
        return MCP.equals(type);
    }
}
