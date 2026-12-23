package com.personalagent.orchestrator.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.personalagent.chat.service.MessageService;
import com.personalagent.config.AgentProperties;
import com.personalagent.host.service.HostRegistry;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.orchestrator.LoopCallbacks;
import com.personalagent.orchestrator.RunObserver;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.DispatchContext;
import com.personalagent.orchestrator.dto.LoopResult;
import com.personalagent.orchestrator.dto.LoopSpec;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.orchestrator.dto.SessionTools;
import com.personalagent.orchestrator.exception.CommandFailedException;
import com.personalagent.orchestrator.exception.LoopLimitException;
import com.personalagent.orchestrator.support.LiveRelay;
import com.personalagent.redis.repository.OrchestratorRepository;
import com.personalagent.skill.tool.SkillViewTool;
import com.personalagent.ws.service.WsSender;

/** 사용자 메시지 1건의 처리 진입점. */
@Service
public class OrchestratorService {

    private final MessageService messageService;
    private final AgentLoop agentLoop;
    private final ToolDispatcher toolDispatcher;
    private final SessionToolsResolver sessionToolsResolver;
    private final OrchestratorRepository orchestratorRepository;
    private final WsSender wsSender;
    private final AgentProperties props;
    private final String mainPrompt;
    private final String cliPrompt;
    private final String mcpPrompt;
    private final String mcpHostPrompt;
    private final HostRegistry hostRegistry;
    private final PromptSnapshots promptSnapshots;
    private final RunningSessions runningSessions;

    public OrchestratorService(MessageService messageService, AgentLoop agentLoop, ToolDispatcher toolDispatcher,
                               SessionToolsResolver sessionToolsResolver, OrchestratorRepository orchestratorRepository,
                               WsSender wsSender, AgentProperties props, HostRegistry hostRegistry,
                               PromptSnapshots promptSnapshots, RunningSessions runningSessions) {
        this.messageService = messageService;
        this.agentLoop = agentLoop;
        this.toolDispatcher = toolDispatcher;
        this.sessionToolsResolver = sessionToolsResolver;
        this.orchestratorRepository = orchestratorRepository;
        this.wsSender = wsSender;
        this.props = props;
        this.hostRegistry = hostRegistry;
        this.promptSnapshots = promptSnapshots;
        this.runningSessions = runningSessions;
        try {
            this.mainPrompt = props.prompts().main().getContentAsString(StandardCharsets.UTF_8);
            this.cliPrompt = props.prompts().cli().getContentAsString(StandardCharsets.UTF_8);
            this.mcpPrompt = props.prompts().mcp().getContentAsString(StandardCharsets.UTF_8);
            this.mcpHostPrompt = props.prompts().mcpHost().getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("시스템 프롬프트를 읽을 수 없습니다", e);
        }
    }

    /** 사용자 메시지를 처리하고 최종 응답 텍스트를 반환한다. 반복 초과 시 LOOP_LIMIT. */
    public String handle(SessionContext ctx, String userText) {
        return handle(ctx, userText, message -> { });
    }

    /**
     * {@link #handle(SessionContext, String)}와 같고, 루프가 만든 메시지(ASSISTANT·TOOL)와 모델 호출 진행을 observer에도 전달한다.
     */
    public String handle(SessionContext ctx, String userText, RunObserver observer) {
        return handle(ctx, userText, observer, props.loop().maxSteps());
    }

    /**
     * 반복 한도를 지정해 처리한다 (MCP 작업). MCP 작업은 한도에 닿으면 한 일과 남은 일을 보고받아
     * {@link LoopLimitException#report()}에 담는다.
     */
    public String handle(SessionContext ctx, String userText, RunObserver observer, int maxSteps) {
        long start = System.currentTimeMillis();
        try {
            Run run = begin(ctx, userText, observer, maxSteps);
            return loop(run, maxSteps);
        } finally {
            orchestratorRepository.addUsedTime(System.currentTimeMillis() - start);
        }
    }

    /**
     * MCP commands: 정해진 명령을 모델 없이 차례로 실행한다. 실패로 멈추면 {@link CommandFailedException}(COMMAND_FAILED).
     * 끝 조건이 맞았거나 instruction이 없으면 서버가 만든 보고로 끝내고, 있으면 이어서 모델이 instruction을 처리한다.
     *
     * @param instruction 명령을 실행한 뒤 엠마가 할 일 (없으면 null)
     */
    public String handleCommands(SessionContext ctx, String instruction, List<ToolCallRequest> calls,
                                 boolean stopOnError, RunObserver observer, int maxSteps) {
        long start = System.currentTimeMillis();
        try {
            Run run = begin(ctx, commandsRequest(instruction, calls.size()), observer, maxSteps);
            AgentLoop.FixedRun fixed = agentLoop.runFixed(calls, stopOnError, run.history(), run.callbacks());
            if (fixed.failure() == null && fixed.stop() == null && instruction != null && !instruction.isBlank()) {
                return loop(run, maxSteps);
            }
            String report = fixed.summary();
            AgentMessage assistant = AgentMessage.assistant(report, List.of());
            run.callbacks().onMessage(assistant);
            if (fixed.failure() != null) {
                throw new CommandFailedException(report);
            }
            return report;
        } finally {
            orchestratorRepository.addUsedTime(System.currentTimeMillis() - start);
        }
    }

    /** commands 작업의 요청 메시지. 이어서 처리하는 모델이 무엇이 먼저 실행됐는지 알게 한다. */
    static String commandsRequest(String instruction, int count) {
        String head = "[요청자가 지정한 명령 " + count + "개를 서버가 차례로 실행했습니다. 결과는 이어지는 도구 결과에 있습니다]";
        return instruction == null || instruction.isBlank() ? head : head + "\n\n" + instruction;
    }

    private record Run(List<AgentMessage> history, LoopSpec spec, LoopCallbacks callbacks) {}

    /** 요청 메시지를 저장하고 루프 사양·콜백을 만든다. */
    private Run begin(SessionContext ctx, String userText, RunObserver observer, int maxSteps) {
        List<AgentMessage> history = messageService.loadHistory(ctx.chatId());
        AgentMessage user = AgentMessage.user(userText);
        messageService.append(ctx.chatId(), user, ctx.userId());
        history.add(user);

        // 기억·스킬 목록은 세션을 시작할 때의 것을 그대로 붙인다 (프롬프트 캐시)
        PromptSnapshots.Snapshot snapshot = promptSnapshots.of(ctx);
        SessionTools tools = sessionToolsResolver.resolve(ctx);
        // 스킬이 없는 세션에는 skill_view 정의를, run_task의 tools로 고르지 않은 worker는 보내지 않는다
        List<ToolDefinition> definitions = sessionToolsResolver.mainDefinitions(tools).stream()
                .filter(d -> ctx.allows(d.name()))
                .filter(d -> !snapshot.skills().isEmpty() || !SkillViewTool.NAME.equals(d.name()))
                .toList();
        LoopSpec spec = new LoopSpec(ctx.model(), PromptSnapshots.withSnapshot(systemPrompt(ctx.client()), snapshot),
                definitions, maxSteps, ctx.client().isMcp(), ctx.client().isCli(), observer.thinking());
        return new Run(history, spec, mainCallbacks(ctx, tools, observer));
    }

    private String loop(Run run, int maxSteps) {
        LoopResult result = agentLoop.run(run.spec(), run.history(), run.callbacks());
        if (result.status() == LoopResult.Status.LIMIT_EXCEEDED) {
            throw new LoopLimitException(maxSteps, result.text());
        }
        return result.text();
    }

    /** 세션 유형별 시스템 프롬프트. cli와 작업 호스트의 MCP 작업은 작업 디렉터리 이름·OS·셸을 채운다. */
    String systemPrompt(ClientInfo client) {
        if (client.targetsHost()) {
            return mcpHostPrompt.replace("{host}", orUnknown(client.host()))
                    .replace("{workspace_name}", orUnknown(client.workspaceName()))
                    .replace("{os}", orUnknown(client.os()))
                    .replace("{shell}", orUnknown(client.shell()));
        }
        if (client.isMcp()) {
            return mcpPrompt;
        }
        if (!client.isCli()) {
            return mainPrompt;
        }
        return cliPrompt.replace("{workspace_name}", orUnknown(client.workspaceName()))
                .replace("{os}", orUnknown(client.os()))
                .replace("{shell}", orUnknown(client.shell()));
    }

    private static String orUnknown(String s) {
        return s == null || s.isBlank() ? "알 수 없음" : s;
    }

    private LoopCallbacks mainCallbacks(SessionContext ctx, SessionTools tools, RunObserver observer) {
        DispatchContext dc = DispatchContext.main(ctx, tools);
        // 상태를 보여 줄 화면: 웹·CLI 연결, 또는 MCP 작업을 실행하는 작업 호스트. 호스트 없는 MCP 작업은 observer로만 전달
        java.util.function.Supplier<String> screen = hostRegistry.screenOf(ctx);
        LiveRelay relay = HostRegistry.hasScreen(ctx)
                ? new LiveRelay(wsSender, screen, ctx.client().wantsChatDelta(), "") : null;
        return new LoopCallbacks() {
            @Override
            public void onMessage(AgentMessage message) {
                String senderId = message.role() == Role.TOOL ? message.toolName() : ctx.agentId();
                messageService.append(ctx.chatId(), message, senderId);
                observer.accept(message);
            }

            @Override
            public String dispatch(ToolCallRequest call) {
                return toolDispatcher.dispatch(dc, call);
            }

            @Override
            public void onStatus(AgentStatus status, String detail) {
                wsSender.status(screen.get(), status, detail);
            }

            @Override
            public void onModelProgress(ModelProgress progress) {
                if (relay != null) {
                    relay.progress(progress);
                }
                observer.onModelProgress(progress);
            }

            @Override
            public void onModelText(String delta) {
                if (relay != null) {
                    relay.text(delta);
                }
            }

            @Override
            public void onStep(int step, int maxSteps) {
                observer.onStep(step, maxSteps);
            }

            @Override
            public Optional<String> beforeFinish() {
                return observer.beforeFinish();
            }

            @Override
            public Optional<String> stopAfter(ToolCallRequest call, String result) {
                return observer.stopAfter(call, result);
            }

            @Override
            public List<String> taskNotes() {
                return observer.taskNotes();
            }

            @Override
            public List<String> takeSteers() {
                return runningSessions.takeSteers(ctx.sessionId());
            }
        };
    }
}
