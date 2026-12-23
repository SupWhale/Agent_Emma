package com.personalagent.mcp.service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.stereotype.Component;

import com.personalagent.common.support.TimeProvider;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.ToolApprover;
import com.personalagent.orchestrator.dto.ApprovalDecision;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.client.dto.ClientToolSpec;
import com.personalagent.tool.client.service.ClientToolCatalog;
import com.personalagent.tool.dto.ToolPreview;
import com.personalagent.tool.service.ToolRegistry;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * MCP 작업의 서버 위험 도구 승인 (설계서 4.5).
 * 1) auto-approve-tools면 바로 실행, 2) approval-mode가 deny면 거절, 3) 작업 호스트가 그 폴더의 항상 허용 목록에 있다고
 * 알린 셸 명령(docs/design/approval-safety-design.md 4.3)이나 run_task로 요청자가 미리 승인한 범위
 * (commands·approve_commands·approve_paths·읽기 전용 명령)면 바로 실행, 4) caller면 작업을 waiting_approval로 멈추고
 * 호출한 에이전트의 respond_approval(또는 approval-timeout)을 기다린다. worker 내부 도구에도 같은 규칙이 적용된다.
 * 미리 확인한 diff가 있으면 승인 요청에 diff를 보여 주고 arguments에서 긴 문자열(old_str·new_str·insert_after·insert_before·content)을 뺀다.
 * 자동 승인은 메인 루프의 호출이면 tool_calls의 approval로, 그 밖(worker 안)이면 approvals에 남는다.
 */
@Component
public class McpApprovalGateway implements ToolApprover {

    /** pending_approval.arguments 최대 길이. 넘으면 자르고 arguments_truncated로 표시한다. */
    static final int MAX_ARGUMENT_CHARS = 50_000;

    /** 작업 호스트가 그 PC·폴더의 항상 허용 목록에 있다고 알린 셸 명령의 자동 승인 사유. */
    static final String ALWAYS_ALLOWED = "PC의 항상 허용 목록(이 폴더)";

    /** 예약 작업(승인할 사람 없음)에서 미리 승인한 범위 밖의 위험 작업을 거절하는 사유. */
    static final String UNATTENDED_REJECTION = "예약 작업이라 승인할 사람이 없어 실행하지 않았습니다. "
            + "필요하면 예약의 approve_commands·approve_paths로 미리 승인해야 합니다";

    /** diff로 대신 보여 주는 인자 (파일 도구). */
    private static final Set<String> DIFF_TOOLS = Set.of("file_edit", "file_write");
    private static final List<String> DIFF_REPLACES = List.of("old_str", "new_str", "insert_after", "insert_before",
            "content");

    private final McpTaskRegistry registry;
    private final ObjectMapper objectMapper;
    private final TimeProvider time;
    private final AgentProperties.Mcp config;
    private final Set<String> autoApprove;

    public McpApprovalGateway(McpTaskRegistry registry, ToolRegistry toolRegistry, ClientToolCatalog clientToolCatalog,
                              ObjectMapper objectMapper, TimeProvider time, AgentProperties props) {
        this.registry = registry;
        this.objectMapper = objectMapper;
        this.time = time;
        this.config = props.mcp();
        // 서버 위험 도구 또는 작업 호스트의 로컬 위험 도구(file_write·file_edit·shell_exec)
        for (String name : config.autoApproveTools()) {
            boolean server = toolRegistry.find(name).isPresent();
            boolean local = clientToolCatalog.find(name).isPresent();
            if (!server && !local) {
                throw new IllegalStateException("agent.mcp.auto-approve-tools에 등록되지 않은 도구가 있습니다: " + name);
            }
            boolean dangerous = toolRegistry.find(name).map(AgentTool::dangerous).orElse(false)
                    || clientToolCatalog.find(name).map(ClientToolSpec::dangerous).orElse(false);
            if (!dangerous) {
                throw new IllegalStateException("agent.mcp.auto-approve-tools에는 위험 도구만 넣을 수 있습니다: " + name);
            }
        }
        this.autoApprove = Set.copyOf(config.autoApproveTools());
    }

    /**
     * 승인을 다른 곳(작업 호스트의 사람)이 받는 위험 도구에 서버 정책만 적용한다.
     * auto-approve 도구는 통과, approval-mode가 deny면 거절 사유를 돌려준다.
     */
    public Optional<String> policyRejection(String toolName) {
        if (autoApprove.contains(toolName) || config.approvalMode() != AgentProperties.Mcp.ApprovalMode.DENY) {
            return Optional.empty();
        }
        return Optional.of("MCP 작업에서는 허용되지 않은 도구입니다: " + toolName);
    }

    @Override
    public ApprovalDecision requestAndWait(SessionContext session, ToolCallRequest call) {
        return requestAndWait(session, call, null);
    }

    @Override
    public ApprovalDecision requestAndWait(SessionContext session, ToolCallRequest call, ToolPreview preview) {
        McpTask task = registry.findBySession(session.sessionId()).orElse(null);
        if (task == null) {
            return ApprovalDecision.reject("작업 정보를 찾을 수 없어 승인을 받을 수 없습니다");
        }
        String approvalId = UUID.randomUUID().toString();
        OffsetDateTime now = time.now();
        if (autoApprove.contains(call.name())) {
            task.recordAutoApproval(call.id(), new McpTask.ApprovalRecord(approvalId, call.name(), true, null,
                    McpTask.DECIDED_BY_AUTO, now));
            return ApprovalDecision.approve();
        }
        if (config.approvalMode() == AgentProperties.Mcp.ApprovalMode.DENY) {
            return ApprovalDecision.reject("MCP 작업에서는 허용되지 않은 도구입니다: " + call.name());
        }
        String raw = call.argumentsJson() == null ? "" : call.argumentsJson();
        Object parsed = arguments(raw);
        Optional<String> rule = preview != null && preview.alwaysAllowed() && "shell_exec".equals(call.name())
                ? Optional.of(ALWAYS_ALLOWED)
                : task.rules().match(call.name(), parsed instanceof JsonNode node ? node : null,
                        preview, windows(session), config.readOnlyAutoApprove());
        if (rule.isPresent()) {
            task.recordAutoApproval(call.id(), new McpTask.ApprovalRecord(approvalId, call.name(), true, rule.get(),
                    McpTask.DECIDED_BY_AUTO, now));
            return ApprovalDecision.approve();
        }
        if (task.options().unattended()) {
            return ApprovalDecision.reject(UNATTENDED_REJECTION);
        }

        Duration timeout = config.approvalTimeout();
        boolean showDiff = preview != null && preview.diff() != null && !preview.diffTruncated()
                && DIFF_TOOLS.contains(call.name()) && parsed instanceof ObjectNode;
        Object shown = parsed;
        if (showDiff) {
            ObjectNode summary = ((ObjectNode) parsed).deepCopy();
            DIFF_REPLACES.forEach(summary::remove);
            shown = summary;
        }
        boolean truncated = !showDiff && raw.length() > MAX_ARGUMENT_CHARS;
        CompletableFuture<McpTask.ApprovalRecord> decision = task.beginApproval(new McpTask.PendingApproval(
                approvalId, call.name(), truncated ? raw.substring(0, MAX_ARGUMENT_CHARS) : shown, truncated,
                now, now.plus(timeout), preview == null ? null : preview.diff(),
                preview != null && preview.diffTruncated(), preview == null ? List.of() : preview.warnings()));
        try {
            return toDecision(decision.get(timeout.toMillis(), TimeUnit.MILLISECONDS));
        } catch (TimeoutException e) {
            if (task.decide(approvalId, false, "승인 대기 시간이 지났습니다", McpTask.DECIDED_BY_TIMEOUT)) {
                return toDecision(decision.join());
            }
            return toDecision(decision.getNow(null));   // 같은 순간 호출자가 결정함
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            task.abandonApproval(approvalId);
            return ApprovalDecision.reject("작업이 취소되었습니다");
        } catch (ExecutionException e) {
            task.abandonApproval(approvalId);
            return ApprovalDecision.reject("승인을 처리하지 못했습니다");
        }
    }

    /** 모델에 전달하는 결정. 거절 이유는 ToolErrors.rejectedWithReason의 앞 문장이 된다. */
    private static ApprovalDecision toDecision(McpTask.ApprovalRecord record) {
        if (record == null) {
            return ApprovalDecision.reject("승인을 처리하지 못했습니다");
        }
        if (record.approved()) {
            return ApprovalDecision.approve();
        }
        if (record.retry()) {
            return ApprovalDecision.revise(record.reason());
        }
        return switch (record.decidedBy()) {
            case McpTask.DECIDED_BY_TIMEOUT -> ApprovalDecision.reject("승인 대기 시간이 지나 거절되었습니다");
            case McpTask.DECIDED_BY_CANCELLED -> ApprovalDecision.reject("작업이 취소되었습니다");
            default -> ApprovalDecision.reject("요청자가 승인하지 않았습니다: "
                    + (record.reason() == null || record.reason().isBlank() ? "사유 없음" : record.reason()));
        };
    }

    /** 작업 호스트가 Windows면 경로를 대소문자 구분 없이 비교한다. */
    private static boolean windows(SessionContext session) {
        String os = session.client().os();
        return os != null && os.toLowerCase(java.util.Locale.ROOT).startsWith("win");
    }

    /** 인자 JSON을 해석되면 객체로, 아니면 원본 문자열로. */
    private Object arguments(String raw) {
        try {
            JsonNode node = objectMapper.readTree(raw);
            return node != null && node.isObject() ? node : raw;
        } catch (RuntimeException e) {
            return raw;
        }
    }
}
