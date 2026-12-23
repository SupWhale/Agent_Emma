package com.personalagent.host.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.skill.dto.SkillSource;

/**
 * 연결된 작업 호스트 (pa host). MCP 작업이 run_task의 client로 이 이름을 지정하면 로컬 도구가 이 연결에서 실행된다.
 *
 * @param sessionId 도구 실행을 보낼 연결의 세션 id (WsSessionRegistry)
 * @param tools     서버 카탈로그에서 채택한 로컬 도구
 * @param approval  위험 도구 승인 방식
 * @param features  호스트가 지원하는 선택 기능 (예: {@value #FEATURE_TOOL_CHECK})
 * @param skills    호스트가 등록 때 보낸 프로젝트 스킬 원문 (.agents/skills, docs/design/memory-skills-design.md 5.2)
 */
public record HostInfo(String name, String sessionId, String version, List<String> tools, String workspaceName,
                       String os, String shell, String workspaceKey, Approval approval, OffsetDateTime connectedAt,
                       List<String> features, List<SkillSource> skills) {

    /** 승인 전에 위험 도구를 미리 확인(diff·경고·셸 구문 검사)하는 {@code tool.check}. */
    public static final String FEATURE_TOOL_CHECK = "tool.check";

    /** caller: 서버가 MCP 승인(요청자·auto-approve)을 받은 뒤 보낸다 / local: 호스트 터미널에서 사람이 승인한다. */
    public enum Approval {
        CALLER, LOCAL;

        public String value() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Optional<Approval> parse(String s) {
            for (Approval a : values()) {
                if (a.value().equals(s)) {
                    return Optional.of(a);
                }
            }
            return Optional.empty();
        }
    }

    public HostInfo {
        tools = tools == null ? List.of() : List.copyOf(tools);
        features = features == null ? List.of() : List.copyOf(features);
        skills = skills == null ? List.of() : List.copyOf(skills);
    }

    /** 스킬 없이. */
    public HostInfo(String name, String sessionId, String version, List<String> tools, String workspaceName,
                    String os, String shell, String workspaceKey, Approval approval, OffsetDateTime connectedAt,
                    List<String> features) {
        this(name, sessionId, version, tools, workspaceName, os, shell, workspaceKey, approval, connectedAt, features,
                List.of());
    }

    /** 선택 기능 없이. */
    public HostInfo(String name, String sessionId, String version, List<String> tools, String workspaceName,
                    String os, String shell, String workspaceKey, Approval approval, OffsetDateTime connectedAt) {
        this(name, sessionId, version, tools, workspaceName, os, shell, workspaceKey, approval, connectedAt, List.of());
    }

    /** 승인 전 미리 확인({@code tool.check})을 지원하는지. */
    public boolean supportsCheck() {
        return features.contains(FEATURE_TOOL_CHECK);
    }

    /** 이 호스트에서 실행하는 MCP 작업의 클라이언트 정보. */
    public ClientInfo toClientInfo() {
        return ClientInfo.mcpOnHost(name, tools, workspaceName, os, shell, workspaceKey);
    }
}
