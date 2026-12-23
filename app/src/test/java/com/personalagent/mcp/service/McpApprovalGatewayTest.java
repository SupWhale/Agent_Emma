package com.personalagent.mcp.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.personalagent.TestProps;
import com.personalagent.common.support.TimeProvider;
import com.personalagent.config.AgentProperties.Mcp.ApprovalMode;
import com.personalagent.config.AgentProperties;
import com.personalagent.mcp.dto.AutoApproveRules;
import com.personalagent.mcp.dto.McpTaskStatus;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.dto.ApprovalDecision;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.tool.FakeTool;
import com.personalagent.tool.service.ToolRegistry;
import com.personalagent.tool.support.ToolErrors;

import tools.jackson.databind.json.JsonMapper;

/** MCP 위험 도구 정책 (설계서 4.5): deny 모드, 자동 허용 검증, 긴 인자 자르기. */
class McpApprovalGatewayTest {

    final TimeProvider time = new TimeProvider();
    final ToolRegistry tools = new ToolRegistry(List.of(new FakeTool("safe", false), new FakeTool("danger", true)));
    final McpTaskRegistry registry = new McpTaskRegistry();
    final McpTask task = new McpTask("t1", 1L, "작업", time::now, s -> { });
    final SessionContext session = new SessionContext("mcp-t1", 1L, "owner", "main", "local", ClientInfo.mcp());

    McpApprovalGateway gateway(ApprovalMode mode, List<String> autoApprove) {
        registry.add(task);
        AgentProperties props = TestProps.withMcp(TestProps.create(Path.of(".")),
                TestProps.mcp("token", mode, autoApprove));
        return new McpApprovalGateway(registry, tools, new com.personalagent.tool.client.service.ClientToolCatalog(props),
                JsonMapper.builder().build(), time, props);
    }

    @Test
    void 작업_호스트의_로컬_위험_도구도_자동_허용_목록에_넣을_수_있음() {
        McpApprovalGateway g = gateway(ApprovalMode.CALLER, List.of("shell_exec"));

        assertThat(g.requestAndWait(session, new ToolCallRequest("c1", "shell_exec", "{}")).approved()).isTrue();
        assertThat(task.snapshot().approvals()).singleElement()
                .satisfies(a -> assertThat(a.decidedBy()).isEqualTo(McpTask.DECIDED_BY_AUTO));
    }

    @Test
    void 로컬_도구라도_위험하지_않으면_자동_허용_목록에_넣을_수_없음() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> gateway(ApprovalMode.CALLER, List.of("file_read")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("위험 도구만");
    }

    @Test
    void 호스트가_직접_승인하는_도구는_서버_정책만_확인() {
        assertThat(gateway(ApprovalMode.CALLER, List.of()).policyRejection("shell_exec")).isEmpty();
        assertThat(gateway(ApprovalMode.DENY, List.of()).policyRejection("shell_exec"))
                .contains("MCP 작업에서는 허용되지 않은 도구입니다: shell_exec");
        assertThat(gateway(ApprovalMode.DENY, List.of("shell_exec")).policyRejection("shell_exec")).isEmpty();
    }

    @Test
    void deny_모드면_위험_도구를_거절하고_기다리지_않음() {
        ApprovalDecision d = gateway(ApprovalMode.DENY, List.of())
                .requestAndWait(session, new ToolCallRequest("c1", "danger", "{}"));

        assertThat(d.approved()).isFalse();
        assertThat(d.reason()).isEqualTo("MCP 작업에서는 허용되지 않은 도구입니다: danger");
        assertThat(ToolErrors.rejectedWithReason(d.reason())).contains("\"REJECTED\"", "실행되지 않았습니다(변경 없음)");
        assertThat(task.status()).isEqualTo(McpTaskStatus.QUEUED);
        assertThat(task.snapshot().approvals()).isEmpty();
    }

    @Test
    void deny_모드에서도_자동_허용_도구는_실행하고_auto로_기록() {
        ApprovalDecision d = gateway(ApprovalMode.DENY, List.of("danger"))
                .requestAndWait(session, new ToolCallRequest("c1", "danger", "{}"));

        assertThat(d.approved()).isTrue();
        assertThat(task.snapshot().approvals()).singleElement()
                .satisfies(r -> assertThat(r.decidedBy()).isEqualTo(McpTask.DECIDED_BY_AUTO));
    }

    @Test
    void 자동_허용_목록은_등록된_위험_도구만() {
        assertThatThrownBy(() -> gateway(ApprovalMode.CALLER, List.of("unknown")))
                .hasMessageContaining("등록되지 않은 도구");
        assertThatThrownBy(() -> gateway(ApprovalMode.CALLER, List.of("safe")))
                .hasMessageContaining("위험 도구만");
    }

    /** 요청자가 미리 승인한 범위가 있는 작업. */
    McpTask taskWithRules(AutoApproveRules rules) {
        McpTask t = new McpTask("t2", 1L, "작업", null, rules, 20, time::now, x -> { });
        registry.add(t);
        return t;
    }

    final SessionContext session2 = new SessionContext("mcp-t2", 1L, "owner", "main", "local", ClientInfo.mcp());

    @Test
    void run_task로_미리_승인한_명령은_기다리지_않고_auto와_사유로_기록() {
        McpApprovalGateway g = gateway(ApprovalMode.CALLER, List.of());
        McpTask t = taskWithRules(AutoApproveRules.of(List.of("deploy.ps1 -Status"), List.of(), false));

        ApprovalDecision d = g.requestAndWait(session2, new ToolCallRequest("c1", "danger",
                "{\"command\":\"deploy.ps1 -Status\"}"));
        assertThat(d.approved()).isFalse();   // danger는 shell_exec가 아니라 규칙 대상이 아님 → 대기 후 시간 초과 거절

        McpTask t3 = new McpTask("t3", 1L, "작업", null, AutoApproveRules.of(List.of("deploy.ps1 -Status"), List.of(),
                false), 20, time::now, x -> { });
        registry.add(t3);
        SessionContext s3 = new SessionContext("mcp-t3", 1L, "owner", "main", "local", ClientInfo.mcp());
        assertThat(g.requestAndWait(s3, new ToolCallRequest("c2", "shell_exec", "{\"command\":\"deploy.ps1 -Status\"}"))
                .approved()).isTrue();
        assertThat(t3.snapshot().approvals()).singleElement().satisfies(a -> {
            assertThat(a.decidedBy()).isEqualTo(McpTask.DECIDED_BY_AUTO);
            assertThat(a.reason()).isEqualTo("approve_commands와 일치");
        });
        assertThat(t3.status()).isEqualTo(McpTaskStatus.QUEUED);
        assertThat(t.snapshot().approvals()).singleElement().satisfies(a -> assertThat(a.decidedBy()).isEqualTo("timeout"));
    }

    @Test
    void 미리_확인한_diff가_있으면_old_str_new_str_대신_diff와_경고를_보여주고_retry면_revise() throws Exception {
        McpApprovalGateway g = gateway(ApprovalMode.CALLER, List.of("danger"));
        McpTask t = taskWithRules(AutoApproveRules.none());
        com.personalagent.tool.dto.ToolPreview preview = new com.personalagent.tool.dto.ToolPreview(
                "--- a/a.py\n+++ b/a.py\n@@ -1 +1 @@\n-x\n+y\n", false, List.of("경고 하나"), null);

        CompletableFuture<ApprovalDecision> waiting = CompletableFuture.supplyAsync(() -> g.requestAndWait(session2,
                new ToolCallRequest("c1", "file_edit", "{\"path\":\"a.py\",\"old_str\":\"x\",\"new_str\":\"y\"}"),
                preview));
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (t.snapshot().pendingApproval() == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        McpTask.PendingApproval pending = t.snapshot().pendingApproval();
        assertThat(pending.diff()).startsWith("--- a/a.py");
        assertThat(pending.warnings()).containsExactly("경고 하나");
        assertThat(pending.arguments().toString()).isEqualTo("{\"path\":\"a.py\"}");
        assertThat(pending.argumentsTruncated()).isFalse();

        assertThat(t.decide(pending.approvalId(), false, "y 대신 z로", McpTask.DECIDED_BY_CALLER, true)).isTrue();
        ApprovalDecision d = waiting.get(5, TimeUnit.SECONDS);
        assertThat(d.revise()).isTrue();
        assertThat(d.reason()).isEqualTo("y 대신 z로");
        assertThat(t.snapshot().approvals()).singleElement().satisfies(a -> assertThat(a.retry()).isTrue());
        assertThat(ToolErrors.revise(d.reason())).contains("\"REVISE_REQUESTED\"", "y 대신 z로", "같은 단계를 다시");
        assertThat(t.taskNotes()).containsExactly("y 대신 z로");   // 작업이 끝날 때까지 요청 끝에 붙는 지적
    }

    @Test
    void 긴_인자는_잘라서_보여주고_arguments_truncated() throws Exception {
        McpApprovalGateway gw = gateway(ApprovalMode.CALLER, List.of());
        String big = "{\"content\":\"" + "x".repeat(McpApprovalGateway.MAX_ARGUMENT_CHARS) + "\"}";

        CompletableFuture<ApprovalDecision> waiting = CompletableFuture.supplyAsync(
                () -> gw.requestAndWait(session, new ToolCallRequest("c1", "danger", big)));
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (task.snapshot().pendingApproval() == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        McpTask.PendingApproval pending = task.snapshot().pendingApproval();

        assertThat(pending.argumentsTruncated()).isTrue();
        assertThat((String) pending.arguments()).hasSize(McpApprovalGateway.MAX_ARGUMENT_CHARS);
        assertThat(task.status()).isEqualTo(McpTaskStatus.WAITING_APPROVAL);
        assertThat(task.decide(pending.approvalId(), false, "잘린 인자는 승인하지 않음", McpTask.DECIDED_BY_CALLER)).isTrue();
        ApprovalDecision d = waiting.get(5, TimeUnit.SECONDS);
        assertThat(d.approved()).isFalse();
        assertThat(d.reason()).isEqualTo("요청자가 승인하지 않았습니다: 잘린 인자는 승인하지 않음");
    }

    @Test
    void 설정_검증_승인_대기는_작업_제한보다_짧아야_함() {
        assertThatThrownBy(() -> new AgentProperties.Mcp("t", List.of(), ApprovalMode.CALLER, List.of(),
                Duration.ofMinutes(30), Duration.ofMinutes(30), 1, 10, Duration.ofSeconds(50), Duration.ofSeconds(55),
                Duration.ofHours(24))).hasMessageContaining("approval-timeout");
        assertThatThrownBy(() -> new AgentProperties.Mcp("t", List.of(), ApprovalMode.CALLER, List.of(),
                Duration.ofMinutes(10), Duration.ofMinutes(30), 1, 10, Duration.ofSeconds(60), Duration.ofSeconds(55),
                Duration.ofHours(24))).hasMessageContaining("default-wait");
        assertThat(new AgentProperties.Mcp("secret", null, ApprovalMode.CALLER, null, Duration.ofMinutes(10),
                Duration.ofMinutes(30), 1, 10, Duration.ofSeconds(50), Duration.ofSeconds(55), Duration.ofHours(24))
                .toString()).doesNotContain("secret");
    }

    static final com.personalagent.tool.dto.ToolPreview ALWAYS =
            new com.personalagent.tool.dto.ToolPreview(null, false, List.of(), false, true);

    @Test
    void S4_PC가_항상_허용이라고_알린_셸_명령은_묻지_않고_사유를_남김() {
        ApprovalDecision d = gateway(ApprovalMode.CALLER, List.of())
                .requestAndWait(session, new ToolCallRequest("c1", "shell_exec", "{\"command\":\"npm test\"}"), ALWAYS);

        assertThat(d.approved()).isTrue();
        assertThat(task.snapshot().approvals()).singleElement()
                .satisfies(a -> assertThat(a.reason()).isEqualTo(McpApprovalGateway.ALWAYS_ALLOWED));
    }

    @Test
    void S4_항상_허용도_deny_정책을_넘지_못함() {
        ApprovalDecision d = gateway(ApprovalMode.DENY, List.of())
                .requestAndWait(session, new ToolCallRequest("c1", "shell_exec", "{\"command\":\"npm test\"}"), ALWAYS);

        assertThat(d.approved()).isFalse();
        assertThat(d.reason()).isEqualTo("MCP 작업에서는 허용되지 않은 도구입니다: shell_exec");
    }
}
