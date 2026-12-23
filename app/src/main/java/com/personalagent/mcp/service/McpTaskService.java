package com.personalagent.mcp.service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.personalagent.chat.service.ChatService;
import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.common.support.RequestClocks;
import com.personalagent.common.support.TimeProvider;
import com.personalagent.config.AgentProperties;
import com.personalagent.host.dto.HostInfo;
import com.personalagent.host.service.HostRegistry;
import com.personalagent.mcp.dto.AutoApproveRules;
import com.personalagent.mcp.dto.McpTaskSpec;
import com.personalagent.mcp.dto.McpTaskStatus;
import com.personalagent.mcp.support.McpTaskCodec;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.orchestrator.dto.ToolFilter;
import com.personalagent.orchestrator.exception.CommandFailedException;
import com.personalagent.orchestrator.exception.LoopLimitException;
import com.personalagent.orchestrator.service.ChatLocks;
import com.personalagent.orchestrator.service.OrchestratorService;
import com.personalagent.redis.repository.McpTaskRepository;
import com.personalagent.skill.dto.Skill;
import com.personalagent.skill.service.SkillCatalog;
import com.personalagent.ws.protocol.HostTaskMessage;
import com.personalagent.ws.service.WsSender;

/**
 * MCP 작업 실행·조회·취소·승인 응답 (설계서 4.4).
 * 작업은 MCP 전용 실행기(동시 max-concurrent-tasks개, 대기열 max-queued-tasks개)에서 돌고, 대화 잠금은 웹·CLI와 공유한다.
 * 상태는 바뀔 때마다 Redis에 저장하며, 응답은 항상 저장된 상태로 만든다.
 */
@Service
public class McpTaskService {

    private static final Logger log = LoggerFactory.getLogger(McpTaskService.class);

    /** 취소·시간 초과로 중단한 모델 루프가 실제로 끝날 때까지 기다리는 최대 시간. 같은 대화의 다음 작업과 섞이지 않게 한다. */
    static final Duration STOP_WAIT = Duration.ofSeconds(5);

    /** 재시작 후 이어 실행하는 작업이 작업 호스트(pa host)의 재연결을 기다리는 최대 시간 (loop-control-design.md 3.1). */
    static final Duration RESUME_HOST_WAIT = Duration.ofSeconds(60);

    private record Outcome(McpTaskStatus status, String result, ErrorCode error, String message) {}

    /**
     * run_task 선택 사항.
     *
     * @param rules             요청자가 이 작업 동안 미리 승인한 범위 (commands면 그 명령들)
     * @param maxSteps          반복 한도 (null이면 mcp.max-steps)
     * @param commands          서버가 모델 없이 차례로 실행할 셸 명령. 비어 있으면 지금처럼 모델이 도구를 부른다
     * @param stopOnError       commands에서 도구 오류나 0이 아닌 종료 코드가 나오면 멈출지
     * @param commandTimeoutSec commands 명령 하나의 제한 시간(초). null이면 shell_exec 기본
     * @param stopWhen          셸 출력(stdout)의 한 줄이 맞으면 모델을 다시 부르지 않고 끝낼 정규식 (없으면 null)
     * @param outputTailLines   조회할 때 따로 정하지 않으면 tool_calls에 담을 출력 끝 줄 수 (null: commands면 20, 아니면 0)
     * @param tools             이 작업에서 쓸 도구·worker (null이면 모두, loop-control-design.md 5장)
     * @param sshHost           commands를 PC 대신 이 원격 서버에서 ssh_exec로 실행 (없으면 null, background-schedule-design.md 3.2)
     * @param unattended        승인할 사람이 없는 작업 (예약). 미리 승인한 범위 밖의 위험 작업은 기다리지 않고 거절
     * @param thinking          모델이 생각(reasoning)을 하고 답할지 (run_task의 thinking, 기본 true)
     */
    public record RunOptions(AutoApproveRules rules, Integer maxSteps, List<String> commands, boolean stopOnError,
                      Integer commandTimeoutSec, Pattern stopWhen, Integer outputTailLines, ToolFilter tools,
                      String sshHost, boolean unattended, boolean thinking) {

        static final int DEFAULT_COMMAND_TAIL_LINES = 20;

        public RunOptions {
            commands = commands == null ? List.of() : List.copyOf(commands);
        }

        /** 생각을 켠 작업. */
        public RunOptions(AutoApproveRules rules, Integer maxSteps, List<String> commands, boolean stopOnError,
                   Integer commandTimeoutSec, Pattern stopWhen, Integer outputTailLines, ToolFilter tools,
                   String sshHost, boolean unattended) {
            this(rules, maxSteps, commands, stopOnError, commandTimeoutSec, stopWhen, outputTailLines, tools, sshHost,
                    unattended, true);
        }

        RunOptions(AutoApproveRules rules, Integer maxSteps) {
            this(rules, maxSteps, List.of(), true, null, null, null, null, null, false);
        }

        /** 예약 실행: 같은 옵션에 승인할 사람이 없음을 표시한다. */
        RunOptions unattendedCopy() {
            return new RunOptions(rules, maxSteps, commands, stopOnError, commandTimeoutSec, stopWhen, outputTailLines,
                    tools, sshHost, true, thinking);
        }

        /** 생각 켜기·끄기만 바꾼 사본 (run_task의 thinking). */
        public RunOptions withThinking(boolean on) {
            return new RunOptions(rules, maxSteps, commands, stopOnError, commandTimeoutSec, stopWhen, outputTailLines,
                    tools, sshHost, unattended, on);
        }

        /** 서버가 정해진 명령을 실행하는 작업인지. */
        boolean fixed() {
            return !commands.isEmpty();
        }

        int defaultTailLines() {
            return outputTailLines != null ? outputTailLines : fixed() ? DEFAULT_COMMAND_TAIL_LINES : 0;
        }
    }

    private final McpTaskRegistry registry;
    private final McpTaskRepository repository;
    private final McpTaskCodec codec;
    private final OrchestratorService orchestratorService;
    private final ChatService chatService;
    private final ChatLocks chatLocks;
    private final ExecutorService agentExecutor;
    private final ExecutorService taskExecutor;
    private final TimeProvider time;
    private final AgentProperties props;
    private final AgentProperties.Mcp config;
    private final HostRegistry hostRegistry;
    private final WsSender wsSender;
    private final RequestClocks clocks;
    private final SkillCatalog skillCatalog;

    public McpTaskService(McpTaskRegistry registry, McpTaskRepository repository, McpTaskCodec codec,
                          OrchestratorService orchestratorService, ChatService chatService, ChatLocks chatLocks,
                          @Qualifier("agentExecutor") ExecutorService agentExecutor,
                          @Qualifier("mcpTaskExecutor") ExecutorService taskExecutor,
                          TimeProvider time, AgentProperties props, HostRegistry hostRegistry, WsSender wsSender,
                          RequestClocks clocks, SkillCatalog skillCatalog) {
        this.registry = registry;
        this.repository = repository;
        this.codec = codec;
        this.orchestratorService = orchestratorService;
        this.chatService = chatService;
        this.chatLocks = chatLocks;
        this.agentExecutor = agentExecutor;
        this.taskExecutor = taskExecutor;
        this.time = time;
        this.props = props;
        this.config = props.mcp();
        this.hostRegistry = hostRegistry;
        this.wsSender = wsSender;
        this.clocks = clocks;
        this.skillCatalog = skillCatalog;
    }

    /**
     * run_task: 작업을 대기열에 넣고 최대 wait 동안 결과를 기다린다. 승인이 필요해지면 바로 돌아온다.
     * commands가 있으면 client(shell_exec가 있는 작업 호스트)나 options의 sshHost가 필요하다.
     *
     * @param instruction commands 작업이면 명령을 실행한 뒤 엠마가 할 일 (없으면 null)
     * @param chatId      이어갈 대화. null이면 새 대화(client_type mcp)
     * @param client      실행할 작업 호스트 이름 (pa host). null이면 서버 작업 공간. 호스트당 작업 1개만 예약한다
     * @param options     미리 승인한 범위·반복 한도·commands 등 선택 사항
     * @param tailLines   응답 tool_calls에 담을 출력 끝 줄 수 (null이면 options의 기본)
     * @param idempotencyKey 이미 이 키로 맡긴 작업이 있으면 새로 만들지 않고 그 작업을 get_task처럼 돌려준다 (없으면 null)
     */
    public Map<String, Object> run(String instruction, Long chatId, String client, Duration wait, RunOptions options,
                                   Integer tailLines, String idempotencyKey) {
        if (options.fixed() && client == null && options.sshHost() == null) {
            throw new AgentException(ErrorCode.INVALID_ARGUMENT, "commands는 client(list_clients의 name)나 "
                    + "server(ssh_exec의 host)와 함께 씁니다. 서버 작업 공간에는 shell_exec가 없습니다");
        }
        String taskId = UUID.randomUUID().toString();
        if (idempotencyKey != null && !repository.claimKey(idempotencyKey, taskId, specTtl())) {
            String existing = repository.findKey(idempotencyKey).orElse(taskId);
            return await(existing, wait, null, tailLines);
        }
        HostInfo host = null;
        try {
            host = client == null ? null : reserveHost(client, taskId);
            if (options.fixed() && host != null && !host.tools().contains("shell_exec")) {
                throw new AgentException(ErrorCode.INVALID_ARGUMENT, "클라이언트 " + client
                        + "에는 shell_exec가 없어 commands를 실행할 수 없습니다 (읽기 전용 pa host)");
            }
            enqueue(taskId, instruction, chatId, host, options);
        } catch (RuntimeException e) {
            hostRegistry.release(client, taskId);
            if (idempotencyKey != null) {
                repository.deleteKey(idempotencyKey);
            }
            throw e;
        }
        return await(taskId, wait, null, tailLines);
    }

    /** 연결된 호스트인지 확인하고 이 작업을 예약한다. */
    private HostInfo reserveHost(String client, String taskId) {
        HostInfo host = hostRegistry.find(client).orElseThrow(() -> new AgentException(
                ErrorCode.CLIENT_NOT_CONNECTED, "연결된 클라이언트가 아닙니다: " + client
                        + ". list_clients로 확인하세요 (연결됨: " + connectedNames() + ")"));
        if (!hostRegistry.tryReserve(client, taskId)) {
            throw new AgentException(ErrorCode.BUSY, "클라이언트 " + client + "는 다른 작업("
                    + hostRegistry.reservedTask(client).orElse("?") + ")을 처리 중입니다. 끝난 뒤 다시 요청하세요");
        }
        return host;
    }

    private String connectedNames() {
        List<String> names = hostRegistry.list().stream().map(HostInfo::name).toList();
        return names.isEmpty() ? "없음 — PC에서 pa host를 실행해야 합니다" : String.join(", ", names);
    }

    private void enqueue(String taskId, String instruction, Long chatId, HostInfo host, RunOptions options) {
        String userId = props.auth().userId();
        // 작업 호스트에서 실행하면 새 대화에 그 PC의 작업 폴더를 기록한다
        Long id = chatId != null ? chatService.get(chatId, userId).getPid()
                : chatService.create(userId, ClientInfo.MCP, host == null ? null : host.workspaceName(),
                        host == null ? null : host.workspaceKey()).getPid();
        if (!chatLocks.tryLock(id)) {
            throw new AgentException(ErrorCode.BUSY, "이 대화는 다른 곳에서 요청을 처리 중입니다 (chat_id " + id + ")");
        }
        int maxSteps = options.maxSteps() == null ? config.maxSteps() : options.maxSteps();
        McpTask task = new McpTask(taskId, id, instruction, host == null ? null : host.name(), options,
                maxSteps, time::now, this::store);
        registry.add(task);
        task.persist();
        repository.saveSpec(taskId, codec.specJson(McpTaskSpec.of(task)), specTtl());
        repository.pushQueued(taskId);
        submit(task, Duration.ZERO);
    }

    /**
     * 실행기에 넣는다. 가득 차면 작업을 지우고 BUSY.
     *
     * @param hostWait 시작할 때 작업 호스트가 연결·예약될 때까지 기다릴 시간 (재시작 후 이어 실행하는 작업만)
     */
    private void submit(McpTask task, Duration hostWait) {
        try {
            task.attachQueued(taskExecutor.submit(() -> execute(task, hostWait)));
        } catch (RejectedExecutionException e) {
            registry.remove(task.taskId());
            repository.removeQueued(task.taskId());
            repository.delete(task.taskId());
            chatLocks.unlock(task.chatId());
            throw new AgentException(ErrorCode.BUSY, "대기 중인 작업이 너무 많습니다 (동시 실행 "
                    + config.maxConcurrentTasks() + "개, 대기 " + config.maxQueuedTasks() + "개). 잠시 후 다시 요청하세요");
        }
    }

    /** 요청 JSON·idempotency_key 보관 기간: 끝나지 않은 작업 Hash와 같다. */
    private Duration specTtl() {
        return config.taskTimeout().plus(config.taskTtl());
    }

    /**
     * 서버가 시작되면 재시작 전에 대기 중이던 작업을 넣은 순서대로 다시 실행기에 넣는다 (loop-control-design.md 3.1).
     * 작업 Hash가 queued가 아니거나 요청 JSON이 없거나 대화 잠금을 잡지 못하면 목록에서만 뺀다 (조회하면 INTERRUPTED).
     */
    @EventListener(ApplicationReadyEvent.class)
    public void resumeQueued() {
        for (String taskId : repository.queued()) {
            Optional<McpTaskSpec> spec = repository.findSpec(taskId).map(codec::spec);
            boolean queued = McpTaskStatus.parse(repository.find(taskId).get("status"))
                    .filter(s -> s == McpTaskStatus.QUEUED).isPresent();
            if (spec.isEmpty() || !queued || registry.find(taskId).isPresent()
                    || !chatLocks.tryLock(spec.get().chatId())) {
                repository.removeQueued(taskId);
                continue;
            }
            McpTaskSpec s = spec.get();
            McpTask task = new McpTask(taskId, s.chatId(), s.instruction(), s.client(), s.options(), s.maxSteps(),
                    time::now, this::store);
            registry.add(task);
            try {
                submit(task, s.client() == null ? Duration.ZERO : RESUME_HOST_WAIT);
                log.info("resumed queued mcp task {}", taskId);
            } catch (AgentException e) {
                log.warn("could not resume mcp task {}: {}", taskId, e.getMessage());
            }
        }
    }

    /**
     * run_task의 skill: 작업할 곳에서 쓸 수 있는 스킬 (작업 호스트면 그 PC의 프로젝트 스킬이 먼저, 그 다음 서버 작업 공간).
     * 이름이 없으면 오류 메시지에 쓸 수 있는 이름을 담는다.
     */
    public Skill skill(String name, String client) {
        List<Skill> project = client == null ? List.of()
                : hostRegistry.find(client).map(h -> skillCatalog.parse(h.skills(), SkillCatalog.PROJECT)).orElse(List.of());
        List<Skill> all = SkillCatalog.merge(project, skillCatalog.parse(skillCatalog.serverSources(), SkillCatalog.SERVER),
                null);
        return all.stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow(() -> new AgentException(
                ErrorCode.INVALID_ARGUMENT, "스킬이 없습니다: " + name + (all.isEmpty() ? " (쓸 수 있는 스킬이 없습니다)"
                        : " (쓸 수 있는 스킬: " + String.join(", ", all.stream().map(Skill::name).toList()) + ")")));
    }

    /** list_clients: 연결된 작업 호스트 (설계서 mcp-host-design.md 4.4). */
    public Map<String, Object> listClients() {
        List<Map<String, Object>> clients = new java.util.ArrayList<>();
        for (HostInfo h : hostRegistry.list()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("name", h.name());
            m.put("workspace", h.workspaceName());
            m.put("os", h.os());
            m.put("shell", h.shell());
            m.put("tools", h.tools());
            m.put("approval", h.approval().value());
            m.put("version", h.version());
            m.put("previews", h.supportsCheck());
            m.put("skills", skillCatalog.parse(h.skills(), SkillCatalog.PROJECT).stream().map(Skill::name).toList());
            m.put("connected_at", h.connectedAt().toString());
            java.util.Optional<String> busy = hostRegistry.reservedTask(h.name());
            m.put("busy", busy.isPresent());
            busy.ifPresent(id -> m.put("task_id", id));
            clients.add(m);
        }
        return Map.of("clients", clients);
    }

    /**
     * get_task: 최대 wait 동안 끝나거나 승인이 필요해질 때까지 기다린 뒤 상태를 돌려준다.
     * since(이전 응답의 cursor)를 주면 tool_calls·approvals에 그 뒤에 생긴 것만 담는다.
     *
     * @param tailLines 셸 도구 출력 끝 몇 줄을 tool_calls에 담을지 (null이면 맡길 때 정한 값)
     */
    public Map<String, Object> get(String taskId, Duration wait, String since, Integer tailLines) {
        return await(taskId, wait, since, tailLines);
    }

    /**
     * respond_approval: 대기 중인 승인을 결정하고, 최대 wait 동안 다음 승인 요청이나 끝날 때까지 기다린 뒤 상태를 돌려준다.
     * 기록까지 끝낸 뒤 기다리므로 wait가 0이어도 결정이 반영된 상태를 돌려준다.
     *
     * @param retry     거절이면서 작업을 끝내지 않고 엠마가 reason대로 고쳐 같은 단계를 다시 요청하게 할지
     * @param tailLines get_task와 같다
     */
    public Map<String, Object> respond(String taskId, String approvalId, boolean approved, String reason,
                                       boolean retry, Duration wait, String since, Integer tailLines) {
        McpTask task = registry.find(taskId).orElse(null);
        if (task == null || !task.decide(approvalId, approved, reason, McpTask.DECIDED_BY_CALLER, retry)) {
            Map<String, Object> current = view(taskId, null);   // 없는 작업이면 TASK_NOT_FOUND
            throw new AgentException(ErrorCode.APPROVAL_NOT_FOUND, "이 작업에는 대기 중인 승인 " + approvalId
                    + "이(가) 없습니다 (작업 상태: " + current.get("status") + "). get_task로 pending_approval을 확인하세요");
        }
        return await(taskId, wait, since, tailLines);
    }

    /** cancel_task: 대기 중이면 바로 취소하고, 실행 중이면 중단을 요청한 뒤 멈출 때까지 잠시 기다린다. 끝난 작업은 그대로 돌려준다. */
    public Map<String, Object> cancel(String taskId) {
        McpTask task = registry.find(taskId).orElse(null);
        if (task != null) {
            if (task.cancelIfQueued()) {
                repository.removeQueued(taskId);
                chatLocks.unlock(task.chatId());
                registry.remove(taskId);
                hostRegistry.release(task.client(), taskId);
            } else {
                task.requestCancel();
                task.await(STOP_WAIT.plusSeconds(1), McpTaskStatus::isFinal);
            }
        }
        return view(taskId, null);
    }

    /**
     * 저장된 작업 상태. Redis에는 끝나지 않은 상태인데 메모리에 없는 작업(서버 재시작으로 사라짐)은 failed/INTERRUPTED로 바꿔 저장한다.
     * 작업은 최종 상태를 저장한 뒤 메모리 목록에서 빠지므로, 메모리를 먼저 확인해야 막 끝난 작업을 잘못 바꾸지 않는다.
     */
    Map<String, Object> view(String taskId, String since) {
        return view(taskId, since, null);
    }

    private Map<String, Object> view(String taskId, String since, Integer tailLines) {
        boolean live = registry.find(taskId).isPresent();
        Map<String, String> hash = repository.find(taskId);
        if (hash.isEmpty()) {
            throw new AgentException(ErrorCode.TASK_NOT_FOUND, "작업을 찾을 수 없습니다: " + taskId
                    + " (끝난 작업은 " + config.taskTtl().toHours() + "시간 동안만 보관합니다)");
        }
        boolean unfinished = McpTaskStatus.parse(hash.get("status")).map(s -> !s.isFinal()).orElse(false);
        if (unfinished && !live) {
            hash.put("status", McpTaskStatus.FAILED.value());
            hash.put("error_code", ErrorCode.INTERRUPTED.name());
            hash.put("error_message", ErrorCode.INTERRUPTED.defaultMessage());
            hash.put("pending_approval", "");
            hash.put("finished_dt", time.now().toString());
            repository.save(taskId, hash, config.taskTtl());
        }
        return codec.toView(hash, since, tailLines);
    }

    private Map<String, Object> await(String taskId, Duration wait, String since, Integer tailLines) {
        registry.find(taskId).ifPresent(task -> task.await(wait, McpTaskStatus::needsCaller));
        return view(taskId, since, tailLines);
    }

    /** MCP 실행기에서 작업 1건 실행. 작업 호스트에서 실행하면 시작할 때 호스트를 다시 찾고, 끝나면 예약을 푼다. */
    private void execute(McpTask task, Duration hostWait) {
        if (!task.start()) {
            return;   // 대기 중 취소됨 (cancel에서 정리)
        }
        repository.removeQueued(task.taskId());
        ClientInfo client = ClientInfo.mcp();
        if (task.client() != null) {
            Optional<HostInfo> host = hostWait.isZero() ? hostRegistry.find(task.client()) : awaitHost(task, hostWait);
            if (host.isEmpty()) {
                chatLocks.unlock(task.chatId());
                if (task.cancelRequested()) {
                    task.finish(McpTaskStatus.CANCELLED, null, null, null);   // 호스트를 기다리는 중 취소
                } else {
                    task.finish(McpTaskStatus.FAILED, null, ErrorCode.CLIENT_NOT_CONNECTED.name(),
                            "클라이언트 " + task.client() + "가 연결되어 있지 않아 작업을 시작하지 못했습니다");
                }
                registry.remove(task.taskId());
                hostRegistry.release(task.client(), task.taskId());
                return;
            }
            client = host.get().toClientInfo();
            notifyHost(task.client(), HostTaskMessage.started(task.taskId(), task.chatId(), task.description()));
        }
        SessionContext ctx = new SessionContext(McpTaskRegistry.sessionId(task.taskId()), task.chatId(),
                props.auth().userId(), props.agentId(), props.defaultModel(), client, task.options().tools());
        CompletableFuture<Void> stopped = new CompletableFuture<>();
        Future<String> run = agentExecutor.submit(() -> {
            try {
                if (!task.fixedCalls().isEmpty()) {
                    return orchestratorService.handleCommands(ctx, task.instruction(), task.fixedCalls(),
                            task.options().stopOnError(), task, task.maxSteps());
                }
                return orchestratorService.handle(ctx, task.instruction(), task, task.maxSteps());
            } finally {
                stopped.complete(null);
            }
        });
        task.attachRun(run);
        Outcome outcome;
        try {
            outcome = outcome(task, run, stopped);
        } finally {
            // 결과를 보이기 전에 푼다: 결과를 받자마자 같은 대화로 보낸 다음 작업이 BUSY가 되지 않게
            chatLocks.unlock(task.chatId());
        }
        task.finish(outcome.status(), outcome.result(), outcome.error() == null ? null : outcome.error().name(),
                outcome.message());
        registry.remove(task.taskId());
        if (task.client() != null) {
            hostRegistry.release(task.client(), task.taskId());
            notifyHost(task.client(), HostTaskMessage.finished(task.taskId(), task.chatId(),
                    task.status().value(), outcome.error() == null ? null : outcome.error().name()));
        }
    }

    /** 재시작 후 이어 실행하는 작업: 작업 호스트가 다시 연결돼 이 작업을 예약할 수 있을 때까지 기다린다. */
    private Optional<HostInfo> awaitHost(McpTask task, Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        while (!task.cancelRequested()) {
            Optional<HostInfo> host = hostRegistry.find(task.client());
            if (host.isPresent() && hostRegistry.tryReserve(task.client(), task.taskId())) {
                return host;
            }
            if (System.nanoTime() > deadline) {
                break;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return Optional.empty();
    }

    /** 작업 호스트에 작업 시작·끝을 알린다 (그때 연결된 같은 이름의 호스트). */
    private void notifyHost(String name, HostTaskMessage message) {
        hostRegistry.find(name).ifPresent(h -> wsSender.hostTask(h.sessionId(), message));
    }

    /** 작업 결과. 제한 시간에는 요청자의 승인을 기다린 시간을 넣지 않는다. */
    private Outcome outcome(McpTask task, Future<String> run, CompletableFuture<Void> stopped) {
        try {
            return new Outcome(McpTaskStatus.COMPLETED,
                    clocks.await(McpTaskRegistry.sessionId(task.taskId()), config.taskTimeout(), run), null, null);
        } catch (CancellationException e) {
            awaitStopped(stopped);
            return new Outcome(McpTaskStatus.CANCELLED, null, null, null);
        } catch (TimeoutException e) {
            run.cancel(true);
            awaitStopped(stopped);
            return failed(ErrorCode.REQUEST_TIMEOUT, "작업 제한 시간(" + config.taskTimeout().toMinutes() + "분)을 넘었습니다");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof LoopLimitException limit) {
                return new Outcome(McpTaskStatus.FAILED, limit.report(), ErrorCode.LOOP_LIMIT, loopLimitMessage(limit));
            }
            if (e.getCause() instanceof CommandFailedException failed) {
                return new Outcome(McpTaskStatus.FAILED, failed.report(), ErrorCode.COMMAND_FAILED,
                        "명령이 실패해 멈췄습니다. tool_calls의 exit_code·output으로 확인하세요"
                                + " (실패해도 계속하려면 stop_on_error: false)");
            }
            ErrorCode code = ErrorCode.of(e.getCause());
            if (code == ErrorCode.INTERNAL_ERROR) {
                log.error("mcp task failed: {}", task.taskId(), e.getCause());
            }
            return failed(code, ErrorCode.messageOf(e.getCause()));
        } catch (InterruptedException e) {
            run.cancel(true);
            Thread.currentThread().interrupt();
            return failed(ErrorCode.INTERRUPTED, ErrorCode.INTERRUPTED.defaultMessage());
        }
    }

    private String loopLimitMessage(LoopLimitException e) {
        return "반복 한도(" + e.maxSteps() + "단계)에 도달해 멈췄습니다. "
                + (e.report() == null ? "" : "result에 엠마가 정리한 한 일과 남은 일이 있습니다. ")
                + "tool_calls로 실제로 한 일을 확인하고, 남은 일은 같은 chat_id로 run_task를 보내 이어가세요"
                + " (max_steps로 한도를 늘릴 수 있음, 최대 " + config.maxStepsLimit() + ")";
    }

    private static Outcome failed(ErrorCode code, String message) {
        return new Outcome(McpTaskStatus.FAILED, null, code, message);
    }

    private static void awaitStopped(CompletableFuture<Void> stopped) {
        try {
            stopped.get(STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            log.warn("stopped mcp task did not finish within {}", STOP_WAIT);
        }
    }

    /** 상태 저장. 끝나지 않은 작업도 TTL을 두어 서버가 비정상 종료돼도 키가 남지 않게 한다. */
    private void store(McpTask.Snapshot snapshot) {
        Duration ttl = snapshot.status().isFinal() ? config.taskTtl() : config.taskTimeout().plus(config.taskTtl());
        repository.save(snapshot.taskId(), codec.toHash(snapshot), ttl);
    }
}
