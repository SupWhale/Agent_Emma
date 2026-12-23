package com.personalagent.mcp.controller;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import com.personalagent.chat.dto.ChatListQuery;
import com.personalagent.chat.dto.ChatListResult;
import com.personalagent.chat.dto.DetailedHistoryItem;
import com.personalagent.chat.service.ChatService;
import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.config.AgentProperties;
import com.personalagent.host.service.HostRegistry;
import com.personalagent.mcp.dto.AutoApproveRules;
import com.personalagent.mcp.service.McpTaskService;
import com.personalagent.mcp.service.ScheduleService;
import com.personalagent.mcp.support.McpTaskCodec;
import com.personalagent.model.dto.Role;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.ToolFilter;
import com.personalagent.orchestrator.service.SessionToolsResolver;

import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import tools.jackson.databind.ObjectMapper;

/**
 * MCP 도구 6종 (설계서 4.3). 결과는 structuredContent와 같은 내용의 JSON 텍스트를 함께 돌려주고,
 * 입력 오류·없는 작업·BUSY는 isError 결과로 돌려준다.
 * 매개변수 이름이 그대로 MCP 입력 이름이 되므로 snake_case로 쓴다.
 */
@Component
public class McpTools {

    private static final Logger log = LoggerFactory.getLogger(McpTools.class);

    static final int MAX_INSTRUCTION_CHARS = 20_000;
    static final int MAX_REASON_CHARS = 500;
    static final int MAX_STOP_WHEN_CHARS = 200;
    static final int MAX_TAIL_LINES = 100;
    static final int MAX_TOOLS = 20;
    static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,100}");
    private static final String SINCE = "직전 응답의 cursor. 주면 tool_calls·approvals에 그 뒤에 생긴 것만 담습니다";
    private static final String TAIL_LINES = "셸 명령(shell_exec·ssh_exec)마다 출력 끝 몇 줄을 tool_calls의 output·stderr에 담을지 "
            + "(0~100, 명령마다 출력 끝 4000자 안에서). 생략하면 run_task에서 정한 값(commands면 기본 20, 아니면 0)";

    private static final String RUN_TASK = """
            개인 서버의 AI 에이전트 엠마(Emma)에게 작업을 맡기고 결과를 기다립니다. \
            엠마는 서버 작업 공간의 파일을 읽고 쓰고, 등록된 원격 서버를 점검(ssh_exec)하며, 하위 에이전트에게 일을 나눠 맡길 수 있습니다. \
            client에 list_clients의 name을 넣으면 서버 대신 그 사용자 PC의 프로젝트 폴더에서 파일·셸 도구를 실행합니다. \
            엠마는 명령 실행·로그 수집·파일 찾기처럼 정해진 일은 정확하지만, 코드 분석이나 큰 파일의 여러 줄 수정은 틀릴 수 있습니다. \
            명령·경로·바꿀 문자열은 글자 그대로 주고, 작업 하나는 몇 단계로 끝나게 나눠 맡기세요. \
            실행할 명령이 이미 정해진 일(빌드·배포·로그 추출·검색 명령)은 instruction 대신 commands로 주세요. \
            서버가 모델 없이 순서대로 실행하고(client 필요) 명령마다 exit_code와 출력 끝부분을 돌려주며, 실패하면 멈춥니다(stop_on_error). \
            출력에서 필요한 부분 골라내기처럼 판단이 필요하면 instruction을 함께 주면 명령을 다 실행한 뒤 엠마가 처리합니다. \
            엠마는 약 70자/초로 쓰므로 출력 전체를 result에 옮겨 적게 하지 마세요(수천 자면 몇 분). \
            바꿀 문자열·명령을 글자 그대로 준 작업처럼 판단할 것이 적으면 thinking: false로 생각을 끄면 빨라집니다. \
            출력은 output_tail_lines로 받으세요. 셸 출력이 결과 한도를 넘으면 전체가 작업 폴더의 .pa/out/에 저장되고 \
            tool_calls의 output_file에 경로가 나옵니다(작업 호스트면 그 PC의 프로젝트 폴더 기준). \
            stop_when(정규식)을 주면 셸 출력에 맞는 줄이 나올 때 모델을 다시 부르지 않고 끝납니다(배포 완료 확인·폴링). \
            파일 쓰기·수정, 셸·ssh 명령 같은 위험한 작업은 실행 전에 status가 waiting_approval이 되고 pending_approval에 도구와 인자가 담깁니다 \
            (파일 변경은 실제 파일 기준 diff, 검토할 점은 warnings). 검토해 respond_approval로 승인하거나 거절하세요. \
            arguments_truncated가 true면 전체 인자를 볼 수 없으니 승인하지 마세요. \
            승인 왕복을 줄이려면 approve_commands(글자 그대로 같은 명령)·approve_paths(경로 패턴)로 이 작업에서 미리 승인할 수 있고, \
            PC가 읽기 전용으로 판정한 셸 명령은 기본으로 승인 없이 실행됩니다(approve_read_only: false로 끔). \
            PC 사용자가 그 폴더에서 항상 허용한 명령(pa approvals)도 승인 없이 실행됩니다. \
            되돌릴 수 없는 명령(루트·홈 폴더 삭제, 디스크 포맷 등)은 승인과 상관없이 실행되지 않고 error BLOCKED로 끝납니다. \
            status가 running이나 queued면 task_id로 get_task를 호출해 이어서 확인합니다. \
            끝나면 result를 tool_calls와 대조해 검증하세요. 엠마의 보고와 실제 실행 결과가 다를 수 있습니다. \
            tool_calls에는 실행한 도구, 셸 명령의 cmd(commands·approve_commands의 번호 #n), exit_code, 자동 승인 사유(approval)가 있고 \
            ok는 도구 오류가 없었다는 뜻이라 명령 성공 여부는 exit_code로 봅니다. approvals에는 호출자가 결정했거나 시간이 지나 거절된 것만 남습니다. \
            미리 승인한 명령 중 실행하지 않은 것은 unexecuted_commands에 나옵니다.""";
    private static final String GET_TASK = """
            run_task로 맡긴 작업의 상태와 결과를 돌려줍니다. 실행 중이면 wait_seconds 동안 끝나거나 승인이 필요해질 때까지 기다립니다. \
            status가 waiting_approval이면 pending_approval을 검토해 respond_approval로 응답하세요. \
            실행 중이면 progress(phase, tool, step/max_steps, output_chars, updated_at)로 진행 상황을 볼 수 있습니다. \
            updated_at이 갱신되고 있으면 작업 중이고, 몇 분 넘게 그대로면 멈췄을 수 있습니다. \
            preview는 지금 만들고 있는 생각·답의 끝부분이라, 출력을 길게 옮겨 적고 있으면 취소를 고려하세요. \
            since에 직전 응답의 cursor를 넣으면 tool_calls·approvals에 그 뒤에 생긴 것만 담아 응답이 짧아집니다.""";
    private static final String RESPOND_APPROVAL = """
            waiting_approval 상태인 작업의 위험 작업(pending_approval)을 승인하거나 거절하고, \
            wait_seconds 동안 다음 승인 요청이나 작업이 끝날 때까지 기다려 그 상태를 돌려줍니다(따로 get_task를 부르지 않아도 됨). \
            거절하면 엠마는 같은 목적의 작업을 다시 시도하지 않고 결과를 보고합니다. \
            retry를 true로 하면 작업을 끝내지 않고, 엠마가 reason(수정 방향)대로 고쳐 같은 단계를 다시 요청합니다. \
            since는 get_task와 같습니다.""";
    private static final String CANCEL_TASK = """
            작업을 취소합니다. 대기 중이면 바로 빼고, 실행 중이거나 승인을 기다리는 중이면 중단합니다(대기 중인 위험 작업은 실행되지 않음). \
            이미 끝난 작업은 상태를 그대로 돌려줍니다.""";
    private static final String LIST_CHATS = "엠마와 나눈 대화 목록(웹·CLI·MCP)을 최근 활동순으로 돌려줍니다.";
    private static final String LIST_CLIENTS = """
            엠마가 작업할 수 있는 사용자 PC(pa host로 연결된 작업 호스트) 목록입니다. \
            run_task의 client에 name을 넣으면 그 PC의 프로젝트 폴더(workspace)에서 작업합니다. \
            tools에 있는 도구만 쓸 수 있고(읽기 전용이면 수정 불가), approval이 caller면 위험 작업을 당신이 승인하고 local이면 PC 앞의 사람이 승인합니다. \
            previews가 true면 승인 전에 PC에서 파일 변경 diff·셸 구문 검사·읽기 전용 판정을 하고, false면 이전 버전 pa라 인자만 보입니다. \
            busy면 그 PC는 다른 작업(task_id)을 처리 중입니다. 목록이 비어 있으면 사용자가 PC에서 pa host를 먼저 실행해야 합니다.""";
    private static final String GET_CHAT_HISTORY = """
            대화 이력을 돌려줍니다. include_tools가 true면 도구 호출 인자와 결과까지 포함하므로, \
            엠마가 실제로 무엇을 했는지 검증할 때 씁니다.""";

    private static final String SCHEDULE_TASK = """
            정해진 시각마다 서버가 작업을 실행하도록 예약합니다(같은 name이면 바꿈). 실행할 것은 run_task와 같습니다: \
            PC(pa host)의 셸 명령(client+commands), 등록된 원격 서버의 ssh_exec 명령(server+commands), 엠마에게 지시(instruction). \
            예약 작업은 승인할 사람이 없어 commands·approve_commands·approve_paths·읽기 전용 명령처럼 미리 승인한 것만 실행하고 \
            나머지 위험 작업은 기다리지 않고 거절합니다. 실행과 알림은 예약마다 하나인 대화(chat_id, 제목 [예약] name)에 남습니다. \
            notify가 always면 매번, problems면 실패했거나 stop_when이 맞지 않았을 때만 알립니다. \
            stop_when에 모두 정상일 때 나오는 줄을 주면 정상일 때는 조용합니다(예: 명령 끝에 && echo BACKUP_OK, stop_when ^BACKUP_OK). \
            client의 PC는 실행할 때 pa host로 연결돼 있어야 합니다. \
            서버가 꺼져 있어 10분 넘게 늦은 실행과, 직전 실행이 끝나지 않았을 때의 실행은 건너뜁니다.""";
    private static final String LIST_SCHEDULES = """
            예약 목록과 다음 실행 시각(next_run_at), 최근 실행(last_run_at, last_status, last_task_id)을 돌려줍니다. \
            last_status의 missed는 서버가 꺼져 있어 건너뜀, not_started는 시작하지 못함(이유는 그 대화의 알림). \
            실행 결과는 get_task(last_task_id)나 get_chat_history(chat_id)로 봅니다.""";
    private static final String DELETE_SCHEDULE = "예약을 지웁니다. 그 대화와 진행 중인 실행은 남습니다.";

    private final McpTaskService taskService;
    private final ChatService chatService;
    private final ObjectMapper objectMapper;
    private final AgentProperties props;
    private final SessionToolsResolver toolsResolver;
    private final ScheduleService scheduleService;

    public McpTools(McpTaskService taskService, ChatService chatService, ObjectMapper objectMapper,
                    AgentProperties props, SessionToolsResolver toolsResolver, ScheduleService scheduleService) {
        this.taskService = taskService;
        this.chatService = chatService;
        this.objectMapper = objectMapper;
        this.props = props;
        this.toolsResolver = toolsResolver;
        this.scheduleService = scheduleService;
    }

    // run_task·schedule_task가 함께 쓰는 입력 설명
    private static final String P_INSTRUCTION = "엠마에게 맡길 작업 지시 (최대 20000자). 무엇을, 어디서, 어떻게 되면 끝인지 "
            + "구체적으로 씁니다. commands가 없으면 필요하고, commands와 함께 주면 명령을 모두 실행한 뒤 엠마가 할 일입니다";
    private static final String P_CLIENT = "작업할 사용자 PC (list_clients의 name). 생략하면 서버 작업 공간에서 실행합니다";
    private static final String P_SERVER = "commands를 PC 대신 이 원격 서버에서 ssh_exec로 실행 (ssh_exec의 host 별칭). "
            + "client와 함께 쓸 수 없습니다";
    private static final String P_MAX_STEPS = "도구 사용 단계(모델 호출) 한도. 기본 20, 최대 50(서버 설정). "
            + "한도에 닿으면 failed(LOOP_LIMIT)이고 result에 엠마가 한 일과 남은 일을 정리합니다";
    private static final String P_APPROVE_COMMANDS = "이 작업에서 승인 없이 실행할 셸 명령 (shell_exec·ssh_exec). "
            + "command가 글자 그대로 같을 때만(앞뒤 공백 무시). 최대 20개";
    private static final String P_APPROVE_PATHS = "이 작업에서 승인 없이 쓰거나 고칠 파일 경로 패턴 (file_write·file_edit, "
            + "작업 폴더 기준). *: 경로 한 단계, **: 여러 단계. 예: Source/Scripts/**. 최대 20개";
    private static final String P_APPROVE_READ_ONLY = "true(기본): PC가 읽기 전용으로 판정한 셸 명령(Get-Content, Select-String, "
            + "git status 등)은 승인 없이 실행. false면 모든 셸 명령에 승인을 요청";
    private static final String P_COMMANDS = "서버가 모델 없이 순서대로 실행할 셸 명령 (client의 shell_exec 또는 server의 ssh_exec, "
            + "최대 20개). 호출자가 준 명령이라 승인 없이 실행하고(PC의 구문 검사는 거침), 명령마다 exit_code와 출력 끝부분을 "
            + "tool_calls에 담습니다. approve_commands와 함께 쓸 수 없습니다";
    private static final String P_STOP_ON_ERROR = "commands에서 도구 오류나 0이 아닌 exit_code가 나오면 멈출지 (기본 true). "
            + "멈추면 failed/COMMAND_FAILED, 남은 명령은 unexecuted_commands";
    private static final String P_COMMAND_TIMEOUT = "commands 명령 하나의 제한 시간(초, 1~1200, client일 때만). 생략하면 120";
    private static final String P_STOP_WHEN = "정규식 (최대 200자). 셸 명령 stdout의 한 줄이 맞으면 모델을 다시 부르지 않고 "
            + "completed로 끝내고 result에 맞은 줄을 넣습니다(commands면 남은 명령도 실행하지 않음). 예: ^DEPLOY_DONE";
    private static final String P_THINKING = "false면 엠마가 생각(reasoning) 없이 바로 답하거나 도구를 부릅니다(기본 true). "
            + "생각에 단계마다 수십 초가 걸리므로, 지시가 글자 그대로라 판단할 것이 적은 작업에서 빨라집니다. "
            + "분석·설계처럼 판단이 필요한 작업에는 켜 두세요";
    private static final String P_TOOLS = "엠마가 이 작업에서 쓸 도구 (최대 20개). 도구·하위 에이전트 이름(file_read, "
            + "worker_file), *가 든 패턴(file_*), 또는 묶음 이름(read-only, code, server). "
            + "생략하면 모든 도구. 고르지 않은 도구는 엠마에게 보이지 않고 불러도 실행되지 않습니다. "
            + "commands에는 shell_exec(server면 ssh_exec)가 필요합니다";

    /** run_task·schedule_task 입력을 검사해 만든 작업 요청. instruction: 스킬 본문을 붙인 지시 (없으면 null). */
    public record TaskRequest(String instruction, String client, int maxSteps, McpTaskService.RunOptions options) {}

    @McpTool(name = "run_task", description = RUN_TASK, annotations = @McpTool.McpAnnotations(
            title = "엠마에게 작업 맡기기", destructiveHint = true, openWorldHint = true))
    public CallToolResult runTask(
            @McpToolParam(required = false, description = P_INSTRUCTION) String instruction,
            @McpToolParam(required = false, description = "이어갈 대화 번호. 생략하면 새 대화로 시작합니다") Long chat_id,
            @McpToolParam(required = false, description = "결과를 기다릴 최대 초 (0~55, 기본 50)") Integer wait_seconds,
            @McpToolParam(required = false, description = P_CLIENT) String client,
            @McpToolParam(required = false, description = P_MAX_STEPS) Integer max_steps,
            @McpToolParam(required = false, description = P_APPROVE_COMMANDS) List<String> approve_commands,
            @McpToolParam(required = false, description = P_APPROVE_PATHS) List<String> approve_paths,
            @McpToolParam(required = false, description = P_APPROVE_READ_ONLY) Boolean approve_read_only,
            @McpToolParam(required = false, description = P_COMMANDS) List<String> commands,
            @McpToolParam(required = false, description = P_STOP_ON_ERROR) Boolean stop_on_error,
            @McpToolParam(required = false, description = P_COMMAND_TIMEOUT) Integer command_timeout_sec,
            @McpToolParam(required = false, description = P_STOP_WHEN) String stop_when,
            @McpToolParam(required = false, description = TAIL_LINES) Integer output_tail_lines,
            @McpToolParam(required = false, description = "먼저 따를 스킬 이름 (작업할 PC 프로젝트나 서버 작업 공간의 .agents/skills, "
                    + "list_clients의 skills). 스킬 본문을 instruction 앞에 붙여 맡깁니다. skill만 주면 그 절차대로 진행합니다")
            String skill,
            @McpToolParam(required = false, description = P_TOOLS) List<String> tools,
            @McpToolParam(required = false, description = "중복 실행 방지 키 (1~100자, 영문·숫자·._:-). 응답을 받지 못해 다시 보낼 때 "
                    + "같은 키를 주면 두 번 실행되지 않고, 처음 맡긴 작업의 상태를 get_task처럼 돌려줍니다")
            String idempotency_key,
            @McpToolParam(required = false, description = P_SERVER) String server,
            @McpToolParam(required = false, description = P_THINKING) Boolean thinking) {
        return call(() -> {
            if (chat_id != null && chat_id <= 0) {
                throw invalid("chat_id가 올바르지 않습니다");
            }
            TaskRequest req = taskRequest(instruction, client, server, max_steps, approve_commands, approve_paths,
                    approve_read_only, commands, stop_on_error, command_timeout_sec, stop_when, output_tail_lines, tools,
                    skill);
            if (idempotency_key != null && !IDEMPOTENCY_KEY.matcher(idempotency_key).matches()) {
                throw invalid("idempotency_key는 1~100자 영문·숫자·._:-여야 합니다");
            }
            McpTaskService.RunOptions options = thinking == null || thinking ? req.options()
                    : req.options().withThinking(false);
            return taskService.run(req.instruction(), chat_id, req.client(), waitOf(wait_seconds), options,
                    options.outputTailLines(), idempotency_key);
        });
    }

    /** run_task·schedule_task 공통 입력 검사 (docs/design/background-schedule-design.md 3.1·3.2). */
    TaskRequest taskRequest(String instruction, String client, String server, Integer maxSteps,
                            List<String> approveCommands, List<String> approvePaths, Boolean approveReadOnly,
                            List<String> commands, Boolean stopOnError, Integer commandTimeoutSec, String stopWhen,
                            Integer outputTailLines, List<String> tools, String skill) {
        List<String> fixed = commands == null ? List.of() : commands;
        boolean withSkill = skill != null && !skill.isBlank();
        String text = fixed.isEmpty() && !withSkill ? requireText(instruction, "instruction")
                : instruction == null || instruction.isBlank() ? null : instruction.strip();
        if (text != null && text.length() > MAX_INSTRUCTION_CHARS) {
            throw invalid("instruction은 최대 " + MAX_INSTRUCTION_CHARS + "자입니다");
        }
        String target = client == null || client.isBlank() ? null : client.strip();
        if (withSkill) {
            com.personalagent.skill.dto.Skill s = taskService.skill(skill.strip(), target);
            text = "[스킬: " + s.name() + "]\n" + s.body() + "\n\n[지시]\n" + (text == null ? "스킬의 절차대로 진행하세요" : text);
        }
        if (target != null && !HostRegistry.NAME.matcher(target).matches()) {
            throw invalid("client는 list_clients의 name이어야 합니다");
        }
        String ssh = server == null || server.isBlank() ? null : server.strip();
        if (ssh != null) {
            if (target != null) {
                throw invalid("client와 server는 함께 쓸 수 없습니다");
            }
            if (fixed.isEmpty()) {
                throw invalid("server는 commands와 함께 씁니다. 엠마에게 맡길 때는 instruction에 서버를 적으면 ssh_exec를 씁니다");
            }
            if (!props.tools().ssh().hosts().containsKey(ssh)) {
                throw invalid("server는 ssh_exec의 host 별칭이어야 합니다 (" + String.join(", ", props.tools().ssh().hosts().keySet())
                        + ")");
            }
            if (commandTimeoutSec != null) {
                throw invalid("command_timeout_sec는 client와 함께 씁니다 (ssh_exec는 서버 설정의 제한 시간)");
            }
        }
        int limit = props.mcp().maxStepsLimit();
        if (maxSteps != null && (maxSteps < 1 || maxSteps > limit)) {
            throw invalid("max_steps는 1~" + limit + "이어야 합니다");
        }
        boolean readOnly = approveReadOnly == null || approveReadOnly;
        AutoApproveRules rules;
        if (fixed.isEmpty()) {
            if (stopOnError != null || commandTimeoutSec != null) {
                throw invalid("stop_on_error·command_timeout_sec는 commands와 함께 씁니다");
            }
            rules = AutoApproveRules.of(approveCommands, approvePaths, readOnly);
        } else {
            if (target == null && ssh == null) {
                throw invalid("commands는 client(list_clients의 name)나 server(ssh_exec의 host)와 함께 씁니다");
            }
            if (approveCommands != null && !approveCommands.isEmpty()) {
                throw invalid("commands와 approve_commands는 함께 쓸 수 없습니다. 실행할 명령은 모두 commands에 넣으세요");
            }
            rules = AutoApproveRules.forCommands(fixed, approvePaths, readOnly);
        }
        long maxTimeout = props.clientTools().shellMaxTimeout().toSeconds();
        if (commandTimeoutSec != null && (commandTimeoutSec < 1 || commandTimeoutSec > maxTimeout)) {
            throw invalid("command_timeout_sec는 1~" + maxTimeout + "이어야 합니다");
        }
        ToolFilter filter = toolFilterOf(tools, fixed.isEmpty() ? null : ssh != null ? "ssh_exec" : "shell_exec");
        McpTaskService.RunOptions options = new McpTaskService.RunOptions(rules, maxSteps,
                fixed.isEmpty() ? List.of() : rules.commands(), stopOnError == null || stopOnError,
                commandTimeoutSec, stopWhenOf(stopWhen), tailLinesOf(outputTailLines), filter, ssh, false);
        return new TaskRequest(text, target, maxSteps == null ? props.mcp().maxSteps() : maxSteps, options);
    }

    /** tools → 도구 필터 (없으면 null: 모든 도구). commands 작업은 그 명령을 실행할 도구(fixedTool)를 써야 한다. */
    private ToolFilter toolFilterOf(List<String> tools, String fixedTool) {
        if (tools == null || tools.isEmpty()) {
            return null;
        }
        if (tools.size() > MAX_TOOLS) {
            throw invalid("tools는 최대 " + MAX_TOOLS + "개입니다");
        }
        ToolFilter filter = toolsResolver.toolFilter(tools, props.mcp().toolsets());
        if (fixedTool != null && !filter.allows(fixedTool)) {
            throw invalid("commands를 쓰려면 tools에 " + fixedTool + "가 있어야 합니다");
        }
        return filter;
    }

    @McpTool(name = "schedule_task", description = SCHEDULE_TASK, annotations = @McpTool.McpAnnotations(
            title = "작업 예약", destructiveHint = true, openWorldHint = true))
    public CallToolResult scheduleTask(
            @McpToolParam(description = "예약 이름 (1~64자, 소문자·숫자·_·-). 같은 이름이면 바꿉니다") String name,
            @McpToolParam(description = "실행 시각. 5필드 cron \"분 시 일 월 요일\"(Asia/Seoul. 예: \"0 9 * * 1-5\" 평일 9시, "
                    + "\"*/30 * * * *\" 30분마다) 또는 @hourly·@daily·@weekly·@monthly") String cron,
            @McpToolParam(required = false, description = "true(기본): 켬, false: 끔(지우지 않음)") Boolean enabled,
            @McpToolParam(required = false, description = "always: 매번 알림, problems: 실패·stop_when 불일치만. "
                    + "생략하면 instruction이 있으면 always, commands만이면 problems") String notify,
            @McpToolParam(required = false, description = P_INSTRUCTION) String instruction,
            @McpToolParam(required = false, description = P_CLIENT) String client,
            @McpToolParam(required = false, description = P_SERVER) String server,
            @McpToolParam(required = false, description = P_COMMANDS) List<String> commands,
            @McpToolParam(required = false, description = P_STOP_ON_ERROR) Boolean stop_on_error,
            @McpToolParam(required = false, description = P_COMMAND_TIMEOUT) Integer command_timeout_sec,
            @McpToolParam(required = false, description = P_STOP_WHEN) String stop_when,
            @McpToolParam(required = false, description = P_APPROVE_COMMANDS) List<String> approve_commands,
            @McpToolParam(required = false, description = P_APPROVE_PATHS) List<String> approve_paths,
            @McpToolParam(required = false, description = P_APPROVE_READ_ONLY) Boolean approve_read_only,
            @McpToolParam(required = false, description = P_MAX_STEPS) Integer max_steps,
            @McpToolParam(required = false, description = P_TOOLS) List<String> tools) {
        return call(() -> scheduleService.save(name, cron, enabled, notify, taskRequest(instruction, client, server,
                max_steps, approve_commands, approve_paths, approve_read_only, commands, stop_on_error,
                command_timeout_sec, stop_when, null, tools, null)));
    }

    @McpTool(name = "list_schedules", description = LIST_SCHEDULES, annotations = @McpTool.McpAnnotations(
            title = "예약 목록", readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public CallToolResult listSchedules() {
        return call(scheduleService::list);
    }

    @McpTool(name = "delete_schedule", description = DELETE_SCHEDULE, annotations = @McpTool.McpAnnotations(
            title = "예약 삭제", destructiveHint = true, idempotentHint = false, openWorldHint = false))
    public CallToolResult deleteSchedule(@McpToolParam(description = "지울 예약 이름") String name) {
        return call(() -> scheduleService.delete(name));
    }

    @McpTool(name = "list_clients", description = LIST_CLIENTS, annotations = @McpTool.McpAnnotations(
            title = "작업할 수 있는 PC 목록", readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public CallToolResult listClients() {
        return call(taskService::listClients);
    }

    @McpTool(name = "get_task", description = GET_TASK, annotations = @McpTool.McpAnnotations(
            title = "작업 상태·결과 확인", readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public CallToolResult getTask(
            @McpToolParam(description = "run_task가 돌려준 task_id") String task_id,
            @McpToolParam(required = false, description = "결과를 기다릴 최대 초 (0~55, 기본 50)") Integer wait_seconds,
            @McpToolParam(required = false, description = SINCE) String since,
            @McpToolParam(required = false, description = TAIL_LINES) Integer output_tail_lines) {
        return call(() -> taskService.get(requireText(task_id, "task_id"), waitOf(wait_seconds), sinceOf(since),
                tailLinesOf(output_tail_lines)));
    }

    @McpTool(name = "respond_approval", description = RESPOND_APPROVAL, annotations = @McpTool.McpAnnotations(
            title = "위험 작업 승인·거절", destructiveHint = true, openWorldHint = true))
    public CallToolResult respondApproval(
            @McpToolParam(description = "작업의 task_id") String task_id,
            @McpToolParam(description = "pending_approval.approval_id") String approval_id,
            @McpToolParam(description = "true: 승인(실행), false: 거절(실행하지 않음)") Boolean approved,
            @McpToolParam(required = false, description = "거절 사유나 수정 방향 (최대 500자). 엠마에게 그대로 전달됩니다")
            String reason,
            @McpToolParam(required = false, description = "거절(approved: false)할 때 true면 작업을 끝내지 않고, "
                    + "엠마가 reason대로 고쳐 같은 단계를 다시 요청합니다 (reason 필요). 기본 false")
            Boolean retry,
            @McpToolParam(required = false, description = "응답한 뒤 다음 승인 요청이나 작업 끝을 기다릴 최대 초 (0~55, 기본 50). "
                    + "0이면 바로 돌아옵니다")
            Integer wait_seconds,
            @McpToolParam(required = false, description = SINCE) String since,
            @McpToolParam(required = false, description = TAIL_LINES) Integer output_tail_lines) {
        return call(() -> {
            if (approved == null) {
                throw invalid("approved가 필요합니다");
            }
            if (reason != null && reason.length() > MAX_REASON_CHARS) {
                throw invalid("reason은 최대 " + MAX_REASON_CHARS + "자입니다");
            }
            boolean again = Boolean.TRUE.equals(retry);
            if (again && approved) {
                throw invalid("retry는 거절(approved: false)할 때만 씁니다");
            }
            if (again && (reason == null || reason.isBlank())) {
                throw invalid("retry에는 reason(엠마가 고칠 방향)이 필요합니다");
            }
            return taskService.respond(requireText(task_id, "task_id"), requireText(approval_id, "approval_id"),
                    approved, reason == null ? null : reason.strip(), again, waitOf(wait_seconds), sinceOf(since),
                    tailLinesOf(output_tail_lines));
        });
    }

    @McpTool(name = "cancel_task", description = CANCEL_TASK, annotations = @McpTool.McpAnnotations(
            title = "작업 취소", destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public CallToolResult cancelTask(@McpToolParam(description = "취소할 작업의 task_id") String task_id) {
        return call(() -> taskService.cancel(requireText(task_id, "task_id")));
    }

    @McpTool(name = "list_chats", description = LIST_CHATS, annotations = @McpTool.McpAnnotations(
            title = "대화 목록", readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public CallToolResult listChats(
            @McpToolParam(required = false, description = "개수 (1~50, 기본 20)") Integer limit,
            @McpToolParam(required = false, description = "건너뛸 개수 (기본 0)") Integer offset,
            @McpToolParam(required = false, description = "유형으로 거르기: web, cli, mcp") String client_type,
            @McpToolParam(required = false, description = "이 낱말들이 모두 든 사용자·엠마 메시지가 있는 대화만 (띄어쓰기로 여러 낱말)")
            String query) {
        return call(() -> {
            if (client_type != null && !List.of(ClientInfo.WEB, ClientInfo.CLI, ClientInfo.MCP).contains(client_type)) {
                throw invalid("client_type은 web, cli, mcp 중 하나여야 합니다");
            }
            ChatListResult r = chatService.list(props.auth().userId(), new ChatListQuery(client_type, null,
                    clamp(limit, 20, 1, 50), offset == null ? 0 : Math.max(0, offset),
                    query == null || query.isBlank() ? null : query.strip()));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("items", r.items().stream().map(c -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("chat_id", c.chatId());
                m.put("title", c.title());
                m.put("client_type", c.clientType());
                m.put("workspace_name", c.workspaceName());
                m.put("created_at", str(c.createdAt()));
                m.put("updated_at", str(c.updatedAt()));
                m.put("message_count", c.messageCount());
                m.put("running", c.running());
                return m;
            }).toList());
            out.put("has_more", r.hasMore());
            return out;
        });
    }

    @McpTool(name = "get_chat_history", description = GET_CHAT_HISTORY, annotations = @McpTool.McpAnnotations(
            title = "대화 이력", readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public CallToolResult getChatHistory(
            @McpToolParam(description = "대화 번호 (run_task 결과의 chat_id)") Long chat_id,
            @McpToolParam(required = false, description = "최근 메시지 개수 (1~200, 기본 10)") Integer limit,
            @McpToolParam(required = false, description = "true면 도구 호출 인자와 결과까지 포함 (기본 false)")
            Boolean include_tools,
            @McpToolParam(required = false, description = "도구 결과를 자르는 길이 (100~20000, 기본 2000)")
            Integer max_result_chars) {
        return call(() -> {
            if (chat_id == null || chat_id <= 0) {
                throw invalid("chat_id가 필요합니다");
            }
            boolean tools = Boolean.TRUE.equals(include_tools);
            List<DetailedHistoryItem> items = chatService.detailedHistory(chat_id, props.auth().userId(),
                    clamp(limit, 10, 1, ChatService.MAX_DETAILED_HISTORY), tools,
                    clamp(max_result_chars, 2000, 100, 20_000));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("chat_id", chat_id);
            out.put("messages", items.stream().map(McpTools::historyItem).toList());
            return out;
        });
    }

    private static Map<String, Object> historyItem(DetailedHistoryItem h) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (h.role() == Role.TOOL) {
            m.put("role", "tool");
            m.put("tool_call_id", h.toolCallId());
            m.put("name", h.toolName());
            m.put("result", h.result());
            m.put("result_chars", h.resultChars());
            m.put("result_truncated", h.resultTruncated());
        } else {
            m.put("role", h.role() == Role.USER ? "user" : "assistant");
            m.put("text", h.text());
            if (!h.toolCalls().isEmpty()) {
                m.put("tool_calls", h.toolCalls().stream().map(c -> {
                    Map<String, Object> call = new LinkedHashMap<>();
                    call.put("id", c.id());
                    call.put("name", c.name());
                    call.put("arguments", c.argumentsJson());
                    return call;
                }).toList());
            }
        }
        m.put("created_at", str(h.createdAt()));
        return m;
    }

    private CallToolResult call(Supplier<Map<String, Object>> action) {
        try {
            Map<String, Object> result = action.get();
            return CallToolResult.builder().structuredContent(result)
                    .addTextContent(objectMapper.writeValueAsString(result)).build();
        } catch (AgentException e) {
            return error(e.code(), e.getMessage());
        } catch (RuntimeException e) {
            log.error("mcp tool failed", e);
            return error(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage());
        }
    }

    private CallToolResult error(ErrorCode code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code.name());
        error.put("message", message);
        Map<String, Object> body = Map.of("error", error);
        return CallToolResult.builder().isError(true).structuredContent(body)
                .addTextContent(objectMapper.writeValueAsString(body)).build();
    }

    /** 기다릴 시간: 생략하면 default-wait, 0~max-wait로 맞춘다. */
    private Duration waitOf(Integer seconds) {
        AgentProperties.Mcp mcp = props.mcp();
        if (seconds == null) {
            return mcp.defaultWait();
        }
        if (seconds < 0) {
            throw invalid("wait_seconds는 0 이상이어야 합니다");
        }
        Duration wait = Duration.ofSeconds(seconds);
        return wait.compareTo(mcp.maxWait()) > 0 ? mcp.maxWait() : wait;
    }

    /** since: 직전 응답의 cursor ("<tool_calls 개수>.<approvals 개수>"). */
    private static String sinceOf(String since) {
        if (since == null || since.isBlank()) {
            return null;
        }
        if (!McpTaskCodec.CURSOR.matcher(since.strip()).matches()) {
            throw invalid("since는 직전 응답의 cursor 값이어야 합니다 (예: 3.1)");
        }
        return since.strip();
    }

    /** stop_when 정규식. 비어 있으면 null. */
    private static Pattern stopWhenOf(String regex) {
        if (regex == null || regex.isBlank()) {
            return null;
        }
        if (regex.length() > MAX_STOP_WHEN_CHARS) {
            throw invalid("stop_when은 최대 " + MAX_STOP_WHEN_CHARS + "자입니다");
        }
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            throw invalid("stop_when 정규식이 올바르지 않습니다: " + e.getDescription());
        }
    }

    private static Integer tailLinesOf(Integer lines) {
        if (lines != null && (lines < 0 || lines > MAX_TAIL_LINES)) {
            throw invalid("output_tail_lines는 0~" + MAX_TAIL_LINES + "이어야 합니다");
        }
        return lines;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw invalid(name + "가 필요합니다");
        }
        return value.strip();
    }

    private static int clamp(Integer value, int defaultValue, int min, int max) {
        return value == null ? defaultValue : Math.max(min, Math.min(max, value));
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    private static AgentException invalid(String message) {
        return new AgentException(ErrorCode.INVALID_ARGUMENT, message);
    }
}
