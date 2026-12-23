package com.personalagent.mcp.service;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.personalagent.mcp.dto.AutoApproveRules;
import com.personalagent.mcp.dto.McpTaskStatus;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.RunObserver;
import com.personalagent.tool.dto.ShellResult;
import com.personalagent.tool.support.ToolErrors;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 실행 중인 MCP 작업 1건의 메모리 상태. 상태가 바뀔 때마다 저장 콜백(Redis)을 부르고 기다리는 호출을 깨운다.
 * 응답은 저장된 상태로 만든다(재시작 후 조회와 같은 경로).
 * 결과를 기다리는 가상 스레드가 오래 멈춰 있으므로 synchronized(캐리어 스레드 고정) 대신 ReentrantLock을 쓴다.
 */
public final class McpTask implements RunObserver {

    /** 진행 저장 간격 (단계·도구가 바뀌면 바로 저장). */
    static final Duration PROGRESS_INTERVAL = Duration.ofSeconds(5);

    /** 셸 도구: tool_calls에 명령·종료 코드·출력 끝부분을 담는다. */
    static final Set<String> SHELL_TOOLS = Set.of("shell_exec", "ssh_exec");
    /** 보관하는 출력 끝부분 (stdout·stderr 각각). 조회할 때 이 안에서 끝 줄을 고른다. */
    public static final int STORED_TAIL_CHARS = 4000;
    /** 미리 승인 목록에 없는 명령을 tool_calls에 보여 주는 길이. */
    static final int CMD_CHARS = 200;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * 실행 중 진행 상황 (get_task의 progress).
     *
     * @param phase       waiting_model / prompt / reasoning / text / tool_call / tool_running
     * @param tool        tool_call·tool_running일 때 도구 이름
     * @param outputChars 이번 모델 호출에서 받은 글자 수
     * @param modelCalls  이 작업에서 모델을 호출한 횟수
     * @param step        지금 단계 (1부터, 0이면 아직 시작 전)
     * @param maxSteps    이 작업의 반복 한도 (단계 수)
     * @param preview     지금 만들고 있는 생각·답·도구 인자의 끝부분 (없으면 null)
     */
    public record Progress(String phase, String tool, long outputChars, int modelCalls, int step, int maxSteps,
                    String preview, OffsetDateTime updatedAt) {}

    /**
     * 승인 대기 정보. arguments는 JSON으로 해석되면 객체, 아니면 원본(너무 길면 잘린) 문자열.
     * 파일 도구를 미리 확인했으면 diff(통합 diff)를 넣고 arguments에서 old_str·new_str·insert_after·insert_before·content를 뺀다.
     */
    public record PendingApproval(String approvalId, String toolName, Object arguments, boolean argumentsTruncated,
                           OffsetDateTime requestedAt, OffsetDateTime expiresAt, String diff, boolean diffTruncated,
                           List<String> warnings) {

        public PendingApproval {
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }

        PendingApproval(String approvalId, String toolName, Object arguments, boolean argumentsTruncated,
                        OffsetDateTime requestedAt, OffsetDateTime expiresAt) {
            this(approvalId, toolName, arguments, argumentsTruncated, requestedAt, expiresAt, null, false, List.of());
        }
    }

    /**
     * 승인 결정.
     *
     * @param decidedBy caller(호출자) / auto(자동 허용) / timeout(대기 시간 초과) / cancelled(작업이 끝나 대기 중단, 기록하지 않음)
     * @param retry     거절하되 엠마가 사유대로 고쳐 같은 단계를 다시 요청하게 했는지
     */
    public record ApprovalRecord(String approvalId, String toolName, boolean approved, String reason, String decidedBy,
                          OffsetDateTime decidedAt, boolean retry) {

        ApprovalRecord(String approvalId, String toolName, boolean approved, String reason, String decidedBy,
                       OffsetDateTime decidedAt) {
            this(approvalId, toolName, approved, reason, decidedBy, decidedAt, false);
        }
    }

    /**
     * 메인 루프가 실행한 도구 (worker 내부 제외). error는 실패·거절 코드(종료 코드가 0이 아닌 셸 명령은 오류가 아님).
     *
     * @param cmd         셸 도구의 명령: 미리 승인 목록(commands·approve_commands)의 번호 "#n", 목록에 없으면 앞부분
     * @param exitCode    셸 도구의 종료 코드
     * @param outputChars 받은 출력 글자 수 (stdout + stderr)
     * @param stdoutTail  stdout 끝부분 (최대 STORED_TAIL_CHARS)
     * @param stderrTail  stderr 끝부분
     * @param approval    승인 없이 실행된 이유 (자동 승인). 호출자가 승인했으면 null
     * @param outputFile  셸 출력이 잘려 전체를 저장한 파일 (작업 폴더 기준). 없으면 null
     */
    public record ToolCallRecord(String name, boolean ok, String error, String cmd, Integer exitCode, Long outputChars,
                          String stdoutTail, String stderrTail, String approval, String outputFile) {

        ToolCallRecord(String name, boolean ok, String error, String cmd, Integer exitCode, Long outputChars,
                       String stdoutTail, String stderrTail, String approval) {
            this(name, ok, error, cmd, exitCode, outputChars, stdoutTail, stderrTail, approval, null);
        }

        ToolCallRecord(String name, boolean ok, String error) {
            this(name, ok, error, null, null, null, null, null, null);
        }
    }

    /**
     * 저장용 상태 사본.
     *
     * @param unexecutedCommands 미리 승인 목록 중 부르지 않은 명령의 번호
     * @param outputTailLines    조회할 때 따로 정하지 않으면 tool_calls에 담을 출력 끝 줄 수
     */
    public record Snapshot(String taskId, McpTaskStatus status, Long chatId, String instruction, OffsetDateTime createdAt,
                    OffsetDateTime startedAt, OffsetDateTime finishedAt, String result, String errorCode,
                    String errorMessage, List<ToolCallRecord> toolCalls, PendingApproval pendingApproval,
                    List<ApprovalRecord> approvals, Progress progress, String client, List<String> unexecutedCommands,
                    int outputTailLines) {}

    static final String DECIDED_BY_CALLER = "caller";
    static final String DECIDED_BY_AUTO = "auto";
    static final String DECIDED_BY_TIMEOUT = "timeout";
    static final String DECIDED_BY_CANCELLED = "cancelled";

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final String taskId;
    private final Long chatId;
    private final String instruction;
    private final String client;
    private final AutoApproveRules rules;
    private final McpTaskService.RunOptions options;
    private final List<ToolCallRequest> fixedCalls;
    private final Map<String, Integer> fixedIndex = new HashMap<>();
    private final int maxSteps;
    private final Supplier<OffsetDateTime> clock;
    private final Consumer<Snapshot> store;
    private final OffsetDateTime createdAt;

    private McpTaskStatus status = McpTaskStatus.QUEUED;
    private OffsetDateTime startedAt;
    private OffsetDateTime finishedAt;
    private String result;
    private String errorCode;
    private String errorMessage;
    private final List<ToolCallRecord> toolCalls = new ArrayList<>();
    private final List<ApprovalRecord> approvals = new ArrayList<>();
    private final Map<String, String> callNames = new HashMap<>();
    /** 셸 도구 호출의 명령 (호출 id → command). */
    private final Map<String, String> callCommands = new HashMap<>();
    /** 이 작업에서 부른 셸 명령 (앞뒤 공백 제거). */
    private final Set<String> calledCommands = new HashSet<>();
    /** 실행한 commands의 번호 (1부터). */
    private final Set<Integer> fixedDone = new HashSet<>();
    /** 결과를 기다리는 메인 루프 호출의 자동 승인 사유 (호출 id → 사유). 결과가 오면 tool_calls에 붙인다. */
    private final Map<String, String> autoReasons = new HashMap<>();
    private PendingApproval pending;
    private CompletableFuture<ApprovalRecord> pendingDecision;
    private Future<?> queued;
    private Future<?> run;
    private boolean cancelRequested;
    private Progress progress;
    private int modelCalls;
    private int step;
    private int stepLimit;
    private long progressSaved;

    McpTask(String taskId, Long chatId, String instruction, Supplier<OffsetDateTime> clock, Consumer<Snapshot> store) {
        this(taskId, chatId, instruction, null, clock, store);
    }

    McpTask(String taskId, Long chatId, String instruction, String client, Supplier<OffsetDateTime> clock,
            Consumer<Snapshot> store) {
        this(taskId, chatId, instruction, client, AutoApproveRules.none(), 0, clock, store);
    }

    /**
     * @param client   실행할 작업 호스트 이름 (없으면 null: 서버 작업 공간)
     * @param rules    요청자가 이 작업 동안 미리 승인한 범위
     * @param maxSteps 반복 한도 (단계 수)
     */
    McpTask(String taskId, Long chatId, String instruction, String client, AutoApproveRules rules, int maxSteps,
            Supplier<OffsetDateTime> clock, Consumer<Snapshot> store) {
        this(taskId, chatId, instruction, client, new McpTaskService.RunOptions(rules, maxSteps), maxSteps, clock,
                store);
    }

    /**
     * @param instruction 맡긴 일. commands 작업이면 명령을 실행한 뒤 엠마가 할 일이고 없으면 null
     * @param options     미리 승인한 범위, commands, 끝 조건 등 run_task 선택 사항
     */
    McpTask(String taskId, Long chatId, String instruction, String client, McpTaskService.RunOptions options,
            int maxSteps, Supplier<OffsetDateTime> clock, Consumer<Snapshot> store) {
        this.taskId = taskId;
        this.chatId = chatId;
        this.instruction = instruction;
        this.client = client;
        this.options = options;
        this.rules = options.rules();
        this.maxSteps = maxSteps;
        this.clock = clock;
        this.store = store;
        this.createdAt = clock.get();
        List<ToolCallRequest> calls = new ArrayList<>();
        for (int i = 0; i < options.commands().size(); i++) {
            String id = "cmd" + (i + 1) + "_" + taskId.substring(0, Math.min(8, taskId.length()));
            String command = options.commands().get(i);
            calls.add(options.sshHost() != null
                    ? new ToolCallRequest(id, "ssh_exec", JSON.createObjectNode().put("host", options.sshHost())
                            .put("command", command).toString())
                    : new ToolCallRequest(id, "shell_exec", commandArguments(command, options.commandTimeoutSec())));
            fixedIndex.put(id, i + 1);
        }
        this.fixedCalls = List.copyOf(calls);
    }

    private static String commandArguments(String command, Integer timeoutSec) {
        ObjectNode args = JSON.createObjectNode().put("command", command);
        if (timeoutSec != null) {
            args.put("timeout_sec", timeoutSec);
        }
        return args.toString();
    }

    String taskId() {
        return taskId;
    }

    public Long chatId() {
        return chatId;
    }

    /** 맡긴 일 (commands 작업이면 명령 뒤에 할 일, 없으면 null). */
    public String instruction() {
        return instruction;
    }

    /** 저장·표시용 작업 설명: 지시문, commands 작업이면 명령 개수와 첫 명령. */
    String description() {
        if (fixedCalls.isEmpty()) {
            return instruction == null ? "" : instruction;
        }
        List<String> commands = options.commands();
        String first = commands.getFirst().strip();
        String head = "[명령 " + commands.size() + "개] " + abbreviate(first, CMD_CHARS)
                + (commands.size() > 1 ? " 외 " + (commands.size() - 1) + "개" : "");
        return instruction == null || instruction.isBlank() ? head : head + "\n\n" + instruction;
    }

    /** 서버가 모델 없이 차례로 실행할 호출 (commands). 없으면 빈 목록. */
    List<ToolCallRequest> fixedCalls() {
        return fixedCalls;
    }

    public McpTaskService.RunOptions options() {
        return options;
    }

    /** 실행할 작업 호스트 이름 (없으면 null). */
    public String client() {
        return client;
    }

    /** 요청자가 이 작업 동안 미리 승인한 범위. */
    AutoApproveRules rules() {
        return rules;
    }

    /** 반복 한도 (단계 수). */
    public int maxSteps() {
        return maxSteps;
    }

    McpTaskStatus status() {
        lock.lock();
        try {
            return status;
        } finally {
            lock.unlock();
        }
    }

    /** 현재 상태를 저장한다 (작업을 만든 직후). */
    void persist() {
        lock.lock();
        try {
            changed();
        } finally {
            lock.unlock();
        }
    }

    /** 대기열 Future 보관. 그 전에 취소됐으면 바로 취소한다. */
    void attachQueued(Future<?> future) {
        lock.lock();
        try {
            queued = future;
            if (status == McpTaskStatus.CANCELLED) {
                future.cancel(false);
            }
        } finally {
            lock.unlock();
        }
    }

    /** 실행 시작. 대기 중 취소됐으면 false. */
    boolean start() {
        lock.lock();
        try {
            if (status != McpTaskStatus.QUEUED) {
                return false;
            }
            status = McpTaskStatus.RUNNING;
            startedAt = clock.get();
            changed();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 모델 루프 Future 보관. 그 전에 취소가 요청됐으면 바로 중단한다. */
    /** 취소를 요청받았는지 (재시작 후 작업 호스트를 기다리는 동안 확인). */
    boolean cancelRequested() {
        lock.lock();
        try {
            return cancelRequested;
        } finally {
            lock.unlock();
        }
    }

    void attachRun(Future<?> future) {
        lock.lock();
        try {
            run = future;
            if (cancelRequested) {
                future.cancel(true);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void accept(AgentMessage message) {
        observe(message);
    }

    /** 모델 호출 진행. 단계·도구가 바뀌면 바로, 그 밖에는 PROGRESS_INTERVAL마다 저장한다. */
    @Override
    public void onModelProgress(ModelProgress p) {
        String phase = switch (p.phase()) {
            case WAITING -> "waiting_model";
            case PROMPT -> "prompt";
            case REASONING -> "reasoning";
            case TEXT -> "text";
            case TOOL_CALL -> "tool_call";
            case DONE -> null;
        };
        if (phase == null) {
            return;
        }
        lock.lock();
        try {
            if (status.isFinal()) {
                return;
            }
            if (p.phase() == ModelProgress.Phase.PROMPT) {
                modelCalls++;
            }
            updateProgress(phase, p.toolName(), p.chars(), p.tail(), false);
        } finally {
            lock.unlock();
        }
    }

    /** 단계 시작. 남은 단계가 progress에 보이도록 바로 저장한다. */
    @Override
    public void onStep(int step, int maxSteps) {
        lock.lock();
        try {
            if (status.isFinal()) {
                return;
            }
            this.step = step;
            this.stepLimit = maxSteps;
            updateProgress(progress == null ? "waiting_model" : progress.phase(),
                    progress == null ? null : progress.tool(), progress == null ? 0 : progress.outputChars(),
                    progress == null ? null : progress.preview(), true);
        } finally {
            lock.unlock();
        }
    }

    /** lock을 가진 상태에서 호출. force면 간격과 관계없이 저장한다. */
    private void updateProgress(String phase, String tool, long chars, String preview, boolean force) {
        boolean changed = force || progress == null || !phase.equals(progress.phase())
                || !java.util.Objects.equals(tool, progress.tool());
        progress = new Progress(phase, tool, chars, modelCalls, step, stepLimit, preview, clock.get());
        long now = System.nanoTime();
        if (changed || now - progressSaved >= PROGRESS_INTERVAL.toNanos()) {
            progressSaved = now;
            changed();
        }
    }

    /** 메인 루프가 만든 메시지로 실행한 도구를 기록한다 (OrchestratorService 관찰자). */
    void observe(AgentMessage message) {
        lock.lock();
        try {
            if (message.role() == Role.ASSISTANT) {
                for (ToolCallRequest c : message.toolCalls()) {
                    callNames.put(c.id(), c.name());
                    String command = SHELL_TOOLS.contains(c.name()) ? command(c.argumentsJson()) : null;
                    if (command != null) {
                        callCommands.put(c.id(), command);
                        calledCommands.add(command.strip());
                    }
                }
                if (!message.toolCalls().isEmpty() && !status.isFinal()) {
                    updateProgress("tool_running", message.toolCalls().getFirst().name(), 0, null, false);
                }
            } else if (message.role() == Role.TOOL) {
                toolCalls.add(toolCallRecord(message));
                changed();
            }
        } finally {
            lock.unlock();
        }
    }

    /** lock을 가진 상태에서 호출: 도구 결과 1건의 기록. */
    private ToolCallRecord toolCallRecord(AgentMessage message) {
        String id = message.toolCallId();
        String name = message.toolName() != null ? message.toolName() : callNames.get(id);
        Optional<String> code = ToolErrors.codeOf(message.result());
        Integer fixed = fixedIndex.get(id);
        if (fixed != null) {
            fixedDone.add(fixed);
        }
        String approval = autoReasons.remove(id);
        if (!SHELL_TOOLS.contains(name)) {
            return new ToolCallRecord(name, code.isEmpty(), code.orElse(null), null, null, null, null, null, approval);
        }
        String cmd = label(id, callCommands.get(id));
        Optional<ShellResult> shell = ShellResult.parse(message.result());
        if (shell.isEmpty()) {
            return new ToolCallRecord(name, code.isEmpty(), code.orElse(null), cmd, null, null, null, null, approval);
        }
        ShellResult r = shell.get();
        boolean hasOutput = r.stdout() != null || r.stderr() != null;
        return new ToolCallRecord(name, code.isEmpty(), code.orElse(null), cmd, r.exitCode(),
                hasOutput ? r.outputChars() : null, tail(r.stdout()), tail(r.stderr()), approval, r.outputFile());
    }

    /** 명령 표시: commands·approve_commands의 번호 "#n", 목록에 없으면 앞부분. */
    private String label(String callId, String command) {
        Integer fixed = fixedIndex.get(callId);
        if (fixed != null) {
            return "#" + fixed;
        }
        if (command == null) {
            return null;
        }
        String c = command.strip();
        int i = rules.commands().indexOf(c);
        if (i >= 0) {
            return "#" + (i + 1);
        }
        return abbreviate(c, CMD_CHARS);
    }

    /** max자를 넘으면 앞부분 + "…". */
    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String tail(String s) {
        return s == null || s.length() <= STORED_TAIL_CHARS ? s : s.substring(s.length() - STORED_TAIL_CHARS);
    }

    /** 셸 도구 인자의 command (없거나 해석할 수 없으면 null). */
    private static String command(String argumentsJson) {
        try {
            JsonNode node = argumentsJson == null ? null : JSON.readTree(argumentsJson);
            JsonNode command = node == null ? null : node.get("command");
            return command != null && command.isString() ? command.asString() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 대기 없이 결정된 승인(자동 허용) 기록. */
    void recordApproval(ApprovalRecord record) {
        recordAutoApproval(null, record);
    }

    /**
     * 자동 승인 기록. 메인 루프의 호출이면 approvals에 따로 남기지 않고 결과가 오면 tool_calls의 approval로 붙인다
     * (응답을 줄이기 위함). worker 안의 호출처럼 tool_calls에 없는 것은 approvals에 남긴다.
     */
    void recordAutoApproval(String toolCallId, ApprovalRecord record) {
        lock.lock();
        try {
            if (toolCallId != null && callNames.containsKey(toolCallId)) {
                autoReasons.put(toolCallId, record.reason() == null || record.reason().isBlank()
                        ? "auto-approve-tools(서버 설정)" : record.reason());
                return;
            }
            approvals.add(record);
            changed();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 모델이 도구 없이 끝내려 할 때: 미리 승인한 명령(approve_commands) 중 부르지 않은 것이 있으면 한 번 되물을 말.
     * commands 작업은 서버가 실행하므로 해당 없음.
     */
    @Override
    public Optional<String> beforeFinish() {
        lock.lock();
        try {
            if (!fixedCalls.isEmpty()) {
                return Optional.empty();
            }
            List<String> missing = rules.commands().stream().filter(c -> !calledCommands.contains(c)).toList();
            if (missing.isEmpty()) {
                return Optional.empty();
            }
            StringBuilder b = new StringBuilder("[자동 확인] 요청자가 이 작업에서 미리 승인한 명령 중 아직 실행하지 않은 것이 있습니다:\n");
            missing.forEach(c -> b.append("- ").append(abbreviate(c, CMD_CHARS)).append("\n"));
            b.append("지시에 있는 명령이면 지금 실행하세요. 일부러 실행하지 않았다면 결과에 무엇을 왜 실행하지 않았는지 적으세요. ")
                    .append("방금 답변과 이 확인 메시지는 요청자에게 전달되지 않았으니 언급하거나 사과하지 마세요.");
            return Optional.of(b.toString());
        } finally {
            lock.unlock();
        }
    }

    /**
     * 요청자가 retry로 거절하며 준 사유 (이 작업에서 받은 순서, 같은 말은 한 번). 메인 루프가 모델을 부를 때마다
     * 요청 메시지 끝에 붙여, 사유가 다음 파일·단계에도 적용되게 한다 (docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-4).
     */
    @Override
    public List<String> taskNotes() {
        lock.lock();
        try {
            return approvals.stream().filter(ApprovalRecord::retry).map(ApprovalRecord::reason)
                    .filter(r -> r != null && !r.isBlank()).map(String::strip).distinct().toList();
        } finally {
            lock.unlock();
        }
    }

    /** run_task의 thinking: false면 모델을 생각 없이 부른다. */
    @Override
    public boolean thinking() {
        return options.thinking();
    }

    /** stop_when이 맞아 끝났을 때 result에 들어가는 말의 앞부분 (예약 알림이 성공 여부를 볼 때 씀). */
    static final String STOP_WHEN_MATCHED = "stop_when 일치";

    /** stop_when: 셸 도구 stdout의 한 줄이 맞으면 작업을 끝낼 말 ("stop_when 일치 (#3): DEPLOY_DONE ok"). */
    @Override
    public Optional<String> stopAfter(ToolCallRequest call, String result) {
        Pattern pattern = options.stopWhen();
        if (pattern == null || !SHELL_TOOLS.contains(call.name())) {
            return Optional.empty();
        }
        String stdout = ShellResult.parse(result).map(ShellResult::stdout).orElse(null);
        if (stdout == null) {
            return Optional.empty();
        }
        for (String line : stdout.split("\\r?\\n")) {
            if (pattern.matcher(line).find()) {
                String matched = line.strip();
                String where;
                lock.lock();
                try {
                    where = label(call.id(), callCommands.getOrDefault(call.id(), command(call.argumentsJson())));
                } finally {
                    lock.unlock();
                }
                return Optional.of(STOP_WHEN_MATCHED + " (" + (where == null ? call.name() : where) + "): "
                        + abbreviate(matched, 300));
            }
        }
        return Optional.empty();
    }

    /** lock을 가진 상태에서 호출: 미리 승인 목록(commands면 그 목록) 중 부르지 않은 명령의 번호. */
    private List<String> unexecutedCommands() {
        List<String> missing = new ArrayList<>();
        if (!fixedCalls.isEmpty()) {
            for (int i = 1; i <= fixedCalls.size(); i++) {
                if (!fixedDone.contains(i)) {
                    missing.add("#" + i);
                }
            }
            return missing;
        }
        List<String> commands = rules.commands();
        for (int i = 0; i < commands.size(); i++) {
            if (!calledCommands.contains(commands.get(i))) {
                missing.add("#" + (i + 1));
            }
        }
        return missing;
    }

    /** 승인 대기 시작. 상태를 waiting_approval로 바꾸고 결정을 받을 Future를 돌려준다. */
    CompletableFuture<ApprovalRecord> beginApproval(PendingApproval approval) {
        lock.lock();
        try {
            CompletableFuture<ApprovalRecord> decision = new CompletableFuture<>();
            if (cancelRequested || status.isFinal()) {
                decision.complete(cancelledRecord(approval));
                return decision;
            }
            pending = approval;
            pendingDecision = decision;
            status = McpTaskStatus.WAITING_APPROVAL;
            changed();
            return decision;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 대기 중인 승인을 결정하고 running으로 돌아간다. 응답을 돌려주기 전에 기록까지 끝내므로 바로 조회해도 반영돼 있다.
     *
     * @return 대기 중인 같은 approval_id가 없으면(다른 작업의 id, 이미 처리됨) false
     */
    boolean decide(String approvalId, boolean approved, String reason, String decidedBy) {
        return decide(approvalId, approved, reason, decidedBy, false);
    }

    /**
     * 대기 중인 승인을 결정한다.
     *
     * @param retry 거절이면서 엠마가 사유대로 고쳐 같은 단계를 다시 요청하게 할지 (작업을 끝내지 않음)
     */
    boolean decide(String approvalId, boolean approved, String reason, String decidedBy, boolean retry) {
        lock.lock();
        try {
            if (pending == null || !pending.approvalId().equals(approvalId)) {
                return false;
            }
            ApprovalRecord record = new ApprovalRecord(approvalId, pending.toolName(), approved, reason, decidedBy,
                    clock.get(), !approved && retry);
            approvals.add(record);
            CompletableFuture<ApprovalRecord> decision = pendingDecision;
            pending = null;
            pendingDecision = null;
            if (status == McpTaskStatus.WAITING_APPROVAL) {
                status = McpTaskStatus.RUNNING;
            }
            changed();
            decision.complete(record);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 승인 대기를 기록 없이 끝낸다 (작업 취소로 대기 스레드가 인터럽트됨). */
    void abandonApproval(String approvalId) {
        lock.lock();
        try {
            if (pending == null || !pending.approvalId().equals(approvalId)) {
                return;
            }
            CompletableFuture<ApprovalRecord> decision = pendingDecision;
            decision.complete(cancelledRecord(pending));
            pending = null;
            pendingDecision = null;
            if (status == McpTaskStatus.WAITING_APPROVAL && !cancelRequested) {
                status = McpTaskStatus.RUNNING;
            }
            changed();
        } finally {
            lock.unlock();
        }
    }

    /** 대기열에 있으면 바로 cancelled로 끝내고 true. 대화 잠금 해제와 정리는 호출한 쪽이 한다. */
    boolean cancelIfQueued() {
        lock.lock();
        try {
            if (status != McpTaskStatus.QUEUED) {
                return false;
            }
            cancelRequested = true;
            if (queued != null) {
                queued.cancel(false);
            }
            status = McpTaskStatus.CANCELLED;
            finishedAt = clock.get();
            changed();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 실행 중이면 중단을 요청한다. 승인 대기 중이면 그 대기도 끝낸다(도구는 실행되지 않음). */
    void requestCancel() {
        lock.lock();
        try {
            if (status.isFinal()) {
                return;
            }
            cancelRequested = true;
            // 먼저 인터럽트해야 승인 대기에서 깨어난 루프가 모델을 다시 부르지 않는다
            if (run != null) {
                run.cancel(true);
            }
            if (pendingDecision != null) {
                pendingDecision.complete(cancelledRecord(pending));
                pending = null;
                pendingDecision = null;
                changed();
            }
        } finally {
            lock.unlock();
        }
    }

    /** 작업 종료. 이미 끝났으면(대기 중 취소) 무시한다. */
    void finish(McpTaskStatus finalStatus, String result, String errorCode, String errorMessage) {
        lock.lock();
        try {
            if (status.isFinal()) {
                return;
            }
            if (pendingDecision != null) {
                pendingDecision.complete(cancelledRecord(pending));
            }
            pending = null;
            pendingDecision = null;
            status = finalStatus;
            this.result = result;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
            finishedAt = clock.get();
            changed();
        } finally {
            lock.unlock();
        }
    }

    /** 상태가 조건을 만족하거나 max가 지날 때까지 기다린다. */
    void await(Duration max, Predicate<McpTaskStatus> until) {
        long left = max.toNanos();
        lock.lock();
        try {
            while (!until.test(status) && left > 0) {
                left = changed.awaitNanos(left);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
        }
    }

    Snapshot snapshot() {
        lock.lock();
        try {
            return new Snapshot(taskId, status, chatId, description(), createdAt, startedAt, finishedAt, result,
                    errorCode, errorMessage, List.copyOf(toolCalls), pending, List.copyOf(approvals), progress, client,
                    unexecutedCommands(), options.defaultTailLines());
        } finally {
            lock.unlock();
        }
    }

    private ApprovalRecord cancelledRecord(PendingApproval approval) {
        return new ApprovalRecord(approval.approvalId(), approval.toolName(), false, "작업이 끝나 승인 대기를 중단했습니다",
                DECIDED_BY_CANCELLED, clock.get());
    }

    /** lock을 가진 상태에서 호출: 저장하고 기다리는 호출을 깨운다. */
    private void changed() {
        store.accept(snapshot());
        this.changed.signalAll();
    }
}
