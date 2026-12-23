package com.personalagent.orchestrator.service;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import com.personalagent.common.support.RequestClocks;
import com.personalagent.config.AgentProperties;
import com.personalagent.host.dto.HostInfo;
import com.personalagent.host.service.HostRegistry;
import com.personalagent.mcp.service.McpApprovalGateway;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.ToolApprover;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.orchestrator.dto.ApprovalDecision;
import com.personalagent.orchestrator.dto.DispatchContext;
import com.personalagent.orchestrator.dto.SessionTools;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.client.dto.ClientToolSpec;
import com.personalagent.tool.client.service.ClientToolCatalog;
import com.personalagent.tool.client.service.ClientToolGateway;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.dto.ToolPreview;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.service.ToolExecutor;
import com.personalagent.tool.service.ToolRegistry;
import com.personalagent.tool.support.ToolArgs;
import com.personalagent.tool.support.ToolErrors;
import com.personalagent.worker.dto.WorkerDefinition;
import com.personalagent.worker.service.WorkerRegistry;
import com.personalagent.worker.service.WorkerService;
import com.personalagent.ws.service.WsSender;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 모델의 도구 호출을 Tool 실행(서버 또는 CLI) 또는 Worker 위임으로 분기한다.
 * 서버 위험 도구는 웹·CLI 세션이면 tool.approval_request로, MCP 작업이면 호출한 에이전트에게 승인을 받는다.
 * CLI 도구는 CLI가 로컬에서 승인한다. 작업 호스트에서 실행하는 MCP 작업의 로컬 위험 도구는 호스트 승인 방식에 따라
 * caller면 호출한 에이전트의 승인을 받아 pre_approved로 보내고, local이면 서버 정책만 확인한 뒤 호스트가 승인한다.
 * 승인을 기다리는 동안에는 그 세션의 제한 시간 시계를 멈춘다 (docs/design/approval-safety-design.md 5장).
 * 인터럽트를 제외한 어떤 경우에도 예외를 던지지 않고 결과 문자열을 반환한다.
 * WorkerService와 서로 의존하므로 WorkerService는 ObjectProvider로 지연 조회한다.
 */
@Component
public class ToolDispatcher {

    private static final Logger log = LoggerFactory.getLogger(ToolDispatcher.class);
    private static final int LOG_LIMIT = 200;

    private final ToolRegistry toolRegistry;
    private final WorkerRegistry workerRegistry;
    private final ObjectProvider<WorkerService> workerService;
    private final ToolExecutor toolExecutor;
    private final ClientToolCatalog clientToolCatalog;
    private final ClientToolGateway clientToolGateway;
    private final ApprovalService approvalService;
    private final McpApprovalGateway mcpApprovalGateway;
    private final HostRegistry hostRegistry;
    private final WsSender wsSender;
    private final ObjectMapper objectMapper;
    private final Path workspaceRoot;
    private final Duration shellMaxTimeout;
    private final RequestClocks clocks;

    public ToolDispatcher(ToolRegistry toolRegistry, WorkerRegistry workerRegistry,
                          ObjectProvider<WorkerService> workerService, ToolExecutor toolExecutor,
                          ClientToolCatalog clientToolCatalog, ClientToolGateway clientToolGateway,
                          ApprovalService approvalService, McpApprovalGateway mcpApprovalGateway,
                          HostRegistry hostRegistry, WsSender wsSender, ObjectMapper objectMapper,
                          AgentProperties props, RequestClocks clocks) {
        this.toolRegistry = toolRegistry;
        this.workerRegistry = workerRegistry;
        this.workerService = workerService;
        this.toolExecutor = toolExecutor;
        this.clientToolCatalog = clientToolCatalog;
        this.clientToolGateway = clientToolGateway;
        this.approvalService = approvalService;
        this.mcpApprovalGateway = mcpApprovalGateway;
        this.hostRegistry = hostRegistry;
        this.wsSender = wsSender;
        this.objectMapper = objectMapper;
        this.workspaceRoot = Path.of(props.tools().workspaceRoot());
        this.shellMaxTimeout = props.clientTools().shellMaxTimeout();
        this.clocks = clocks;
    }

    /** 도구 호출 1건 처리. */
    public String dispatch(DispatchContext dc, ToolCallRequest call) {
        String name = call.name();
        log.info("dispatch {} args={}", name, abbreviate(call.argumentsJson()));
        String result;
        try {
            result = doDispatch(dc, call);
        } catch (RuntimeException e) {
            log.warn("dispatch failed: {}", name, e);
            result = ToolErrors.of("FAILED", String.valueOf(e.getMessage()));
        }
        log.info("result {} -> {}", name, abbreviate(result));
        return result;
    }

    private String doDispatch(DispatchContext dc, ToolCallRequest call) {
        String name = call.name();
        Optional<WorkerDefinition> worker = workerRegistry.find(name);
        if (worker.isPresent()) {
            if (!dc.allowWorkers() || !dc.session().allows(name)) {
                return ToolErrors.of("UNKNOWN_TOOL", "사용할 수 없는 도구입니다: " + name);
            }
            JsonNode workerArgs = parseArguments(call.argumentsJson());
            List<String> tasks = workerTasks(workerArgs);
            if (tasks == null) {
                return ToolErrors.of("INVALID_ARGUMENTS", "task(문자열) 또는 tasks(문자열 1~" + WorkerRegistry.MAX_TASKS
                        + "개) 중 하나가 필요합니다");
            }
            String context = text(workerArgs, "context");
            onStatus(dc, AgentStatus.WORKER_RUNNING, tasks.size() == 1 ? name : name + " (" + tasks.size() + "개)");
            return tasks.size() == 1
                    ? workerService.getObject().delegate(dc.session(), worker.get(), tasks.get(0), context)
                    : workerService.getObject().delegateAll(dc.session(), worker.get(), tasks, context);
        }

        Optional<SessionTools.ToolRoute> route = dc.tools().route(name);
        if (route.isEmpty() || !dc.allowedTools().contains(name)) {
            return ToolErrors.of("UNKNOWN_TOOL", "사용할 수 없는 도구입니다: " + name);
        }

        JsonNode args = parseArguments(call.argumentsJson());
        if (args == null) {
            return ToolErrors.of("INVALID_ARGUMENTS", "인자 JSON을 해석할 수 없습니다");
        }
        Optional<String> token = ToolArgs.controlToken(args);
        if (token.isPresent()) {
            return ToolErrors.of("INVALID_ARGUMENTS", "인자에 모델 제어 토큰(" + token.get()
                    + ")이 섞여 있어 실행하지 않았습니다. 토큰을 빼고 의도한 값만 넣어 다시 호출하세요");
        }

        if (route.get() == SessionTools.ToolRoute.CLIENT) {
            ClientToolSpec spec = clientToolCatalog.find(name).orElseThrow();
            if (dc.session().client().targetsHost()) {
                return dispatchToHost(dc, spec, call, args);
            }
            onStatus(dc, AgentStatus.TOOL_RUNNING, name);
            return clientToolGateway.execute(dc.session().sessionId(), spec, call, false, clientTimeout(spec, args));
        }

        Optional<AgentTool> tool = toolRegistry.find(name);
        if (tool.isEmpty()) {
            return ToolErrors.of("UNKNOWN_TOOL", "사용할 수 없는 도구입니다: " + name);
        }
        if (dc.session().client().isCli() || dc.session().client().targetsHost()) {
            wsSender.toolActivity(hostRegistry.screenOf(dc.session()).get(), name, call.argumentsJson());
        }

        // 이 세션의 file_read가 서버에서 실행되면 잘린 ssh_exec 출력을 서버 작업 공간에 남겨 모델이 읽을 수 있게 한다
        boolean filesOnServer = dc.tools().route("file_read").filter(r -> r == SessionTools.ToolRoute.SERVER).isPresent();
        ToolContext toolContext = new ToolContext(dc.session().sessionId(), workspaceRoot, dc.session().chatId(),
                filesOnServer);
        if (tool.get().dangerous()) {
            // 실행해도 실패할 작업(old_str 불일치 등)은 승인을 묻지 않고 돌려준다
            ToolPreview preview;
            try {
                preview = tool.get().preview(args, toolContext).orElse(null);
            } catch (ToolFailureException e) {
                return ToolErrors.of(e.code(), e.getMessage() + " (승인 요청 전 확인에서 걸려 실행하지 않았습니다)");
            } catch (Exception e) {
                log.debug("preview failed: {}", name, e);
                preview = null;
            }
            onStatus(dc, AgentStatus.WAITING_APPROVAL, name);
            boolean mcp = dc.session().client().isMcp();
            ToolApprover approver = mcp ? mcpApprovalGateway : approvalService;
            ToolPreview shown = preview;
            ApprovalDecision decision = clocks.paused(dc.session().sessionId(),
                    () -> approver.requestAndWait(dc.session(), call, shown));
            if (!decision.approved()) {
                return notApproved(decision, mcp);
            }
        }

        onStatus(dc, AgentStatus.TOOL_RUNNING, name);
        return toolExecutor.executeSafely(tool.get(), args, toolContext);
    }

    /** 승인되지 않은 작업의 결과: 고쳐서 다시 요청(REVISE_REQUESTED) 또는 거절(REJECTED). */
    private static String notApproved(ApprovalDecision decision, boolean mcp) {
        if (decision.revise()) {
            return ToolErrors.revise(decision.reason());
        }
        return mcp ? ToolErrors.rejectedWithReason(decision.reason()) : ToolErrors.rejected(decision.reason());
    }

    /** 로컬 도구의 이번 호출 제한 시간. shell_exec는 timeout_sec를 shell-max-timeout까지 따른다. */
    Duration clientTimeout(ClientToolSpec spec, JsonNode args) {
        JsonNode requested = args.get("timeout_sec");
        if (!"shell_exec".equals(spec.name()) || requested == null || !requested.isIntegralNumber()
                || requested.asLong() < 1) {
            return spec.timeout();
        }
        Duration wanted = Duration.ofSeconds(requested.asLong());
        return wanted.compareTo(shellMaxTimeout) > 0 ? shellMaxTimeout : wanted;
    }

    /**
     * 작업 호스트에서 로컬 도구 실행 (설계서 mcp-host-design.md 4.5). 호스트는 호출할 때마다 이름으로 찾는다(재연결하면 새 연결로).
     * 위험 도구: caller면 호스트가 지원할 때 먼저 미리 확인(tool.check)하고, 호출한 에이전트의 승인(MCP 승인 흐름) 뒤
     * pre_approved로 보낸다. 미리 확인에서 걸리면 승인을 묻지 않고 그 오류를 돌려준다. local이면 서버 정책(deny)만 확인한다.
     */
    private String dispatchToHost(DispatchContext dc, ClientToolSpec spec, ToolCallRequest call, JsonNode args) {
        String hostName = dc.session().client().host();
        Optional<HostInfo> host = hostRegistry.find(hostName);
        if (host.isEmpty()) {
            return hostDisconnected(hostName);
        }
        boolean preApproved = false;
        if (spec.dangerous()) {
            if (host.get().approval() == HostInfo.Approval.CALLER) {
                ToolPreview preview = null;
                if (host.get().supportsCheck()) {
                    onStatus(dc, AgentStatus.TOOL_RUNNING, spec.name() + " 미리 확인");
                    ClientToolGateway.Check check = clientToolGateway.check(host.get().sessionId(), spec, call);
                    if (check.error() != null) {
                        return check.error();
                    }
                    preview = check.preview();
                }
                onStatus(dc, AgentStatus.WAITING_APPROVAL, spec.name());
                ToolPreview shown = preview;
                ApprovalDecision decision = clocks.paused(dc.session().sessionId(),
                        () -> mcpApprovalGateway.requestAndWait(dc.session(), call, shown));
                if (!decision.approved()) {
                    return notApproved(decision, true);
                }
                preApproved = true;
                // 승인을 기다리는 동안 다시 연결했을 수 있다
                host = hostRegistry.find(hostName);
                if (host.isEmpty()) {
                    return hostDisconnected(hostName);
                }
            } else {
                Optional<String> denied = mcpApprovalGateway.policyRejection(spec.name());
                if (denied.isPresent()) {
                    return ToolErrors.rejectedWithReason(denied.get());
                }
            }
        }
        onStatus(dc, AgentStatus.TOOL_RUNNING, spec.name());
        return clientToolGateway.execute(host.get().sessionId(), dc.session().sessionId(), spec, call, preApproved,
                clientTimeout(spec, args));
    }

    private static String hostDisconnected(String hostName) {
        return ToolErrors.of("CLIENT_DISCONNECTED", "클라이언트 '" + hostName
                + "'가 연결되어 있지 않습니다. 같은 작업을 반복하지 말고 지금까지의 결과를 보고하세요");
    }

    /** 인자 JSON 파싱. 비어 있으면 빈 객체, 객체가 아니거나 파싱 실패면 null. */
    private JsonNode parseArguments(String json) {
        if (json == null || json.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            return node != null && node.isObject() ? node : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** worker 작업 목록: task 하나 또는 tasks(1~MAX_TASKS개). 둘 다 있거나 없거나 형식이 틀리면 null. */
    static List<String> workerTasks(JsonNode args) {
        if (args == null) {
            return null;
        }
        String task = text(args, "task");
        JsonNode list = args.get("tasks");
        boolean hasList = list != null && !list.isNull();
        if (task != null && !hasList) {
            return List.of(task);
        }
        if (task != null || !hasList || !list.isArray() || list.isEmpty() || list.size() > WorkerRegistry.MAX_TASKS) {
            return null;
        }
        List<String> tasks = new java.util.ArrayList<>();
        for (JsonNode t : list) {
            if (!t.isString() || t.asString().isBlank()) {
                return null;
            }
            tasks.add(t.asString());
        }
        return tasks;
    }

    /** 비어 있지 않은 문자열 인자, 없으면 null. */
    private static String text(JsonNode args, String field) {
        JsonNode v = args == null ? null : args.get(field);
        return v != null && v.isString() && !v.asString().isBlank() ? v.asString() : null;
    }

    private void onStatus(DispatchContext dc, AgentStatus status, String detail) {
        wsSender.status(hostRegistry.screenOf(dc.session()).get(), status, dc.statusPrefix() + detail);
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "null";
        }
        return s.length() <= LOG_LIMIT ? s : s.substring(0, LOG_LIMIT) + "...";
    }
}
