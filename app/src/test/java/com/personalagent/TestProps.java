package com.personalagent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.core.io.ByteArrayResource;

import com.personalagent.config.AgentProperties.SshHost;
import com.personalagent.config.AgentProperties;

/** 단위 테스트용 AgentProperties. */
public final class TestProps {

    private TestProps() {
    }

    public static AgentProperties create(Path workspace) {
        return create(workspace, 1024 * 1024, Duration.ofSeconds(5),
                Map.of("home-server", new SshHost("127.0.0.1", 22, "tester", "/nonexistent/id_ed25519")));
    }

    /** MCP 설정만 바꾼 사본. */
    public static AgentProperties withMcp(AgentProperties p, AgentProperties.Mcp mcp) {
        return new AgentProperties(p.orchestratorId(), p.agentId(), p.auth(), p.defaultModel(), p.models(),
                p.prompts(), p.loop(), p.modelCall(), p.history(), p.approval(), p.session(), p.workerCall(),
                p.tools(), p.clientTools(), mcp, p.workers());
    }

    /** 테스트용 MCP 설정 (승인 대기 2초, 작업 20초). */
    public static AgentProperties.Mcp mcp(String token, AgentProperties.Mcp.ApprovalMode mode, List<String> autoApprove) {
        return new AgentProperties.Mcp(token, List.of(), mode, autoApprove, Duration.ofSeconds(2), Duration.ofSeconds(20),
                1, 2, Duration.ofSeconds(5), Duration.ofSeconds(55), Duration.ofHours(24));
    }

    public static AgentProperties create(Path workspace, long maxReadBytes, Duration sshTimeout,
                                         Map<String, SshHost> sshHosts) {
        return new AgentProperties(
                "orch-test", "main",
                new AgentProperties.Auth("owner", "token"),
                "local",
                List.of(new AgentProperties.ModelConfig("local", "http://localhost:8080", "m", 1.0, 0.95, 64, 32768)),
                new AgentProperties.Prompts(new ByteArrayResource("sys".getBytes()),
                        new ByteArrayResource("cli {workspace_name} {os} {shell}".getBytes()),
                        new ByteArrayResource("mcp".getBytes())),
                new AgentProperties.Loop(10, Duration.ofMinutes(10)),
                new AgentProperties.ModelCall(2, Duration.ofMillis(1), Duration.ofSeconds(5)),
                new AgentProperties.History(100, 0.6, 0.45),
                new AgentProperties.Approval(Duration.ofSeconds(60)),
                new AgentProperties.Session(Duration.ofMinutes(30)),
                new AgentProperties.WorkerCall(Duration.ofHours(24)),
                new AgentProperties.Tools(8000, workspace.toString(),
                        new AgentProperties.FileTool(Duration.ofSeconds(10), maxReadBytes),
                        new AgentProperties.Ssh(sshTimeout, "/nonexistent/known_hosts", sshHosts)),
                new AgentProperties.ClientTools(Duration.ofSeconds(1), Duration.ofSeconds(3),
                        Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(2)),
                new AgentProperties.Mcp("", List.of(), AgentProperties.Mcp.ApprovalMode.CALLER, List.of(),
                        Duration.ofMinutes(10), Duration.ofMinutes(30), 1, 10, Duration.ofSeconds(50),
                        Duration.ofSeconds(55), Duration.ofHours(24)),
                Map.of());
    }
}
