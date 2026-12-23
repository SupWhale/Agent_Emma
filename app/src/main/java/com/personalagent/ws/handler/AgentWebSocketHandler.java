package com.personalagent.ws.handler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import com.personalagent.chat.dto.ChatListQuery;
import com.personalagent.chat.dto.ChatListResult;
import com.personalagent.chat.dto.HistoryItem;
import com.personalagent.chat.entity.Chat;
import com.personalagent.chat.service.ChatService;
import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.common.support.RequestClocks;
import com.personalagent.common.support.TimeProvider;
import com.personalagent.config.AgentProperties;
import com.personalagent.host.dto.HostInfo;
import com.personalagent.host.service.HostRegistry;
import com.personalagent.model.dto.Role;
import com.personalagent.model.service.ModelRouter;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.orchestrator.service.ApprovalService;
import com.personalagent.orchestrator.service.ChatLocks;
import com.personalagent.orchestrator.service.OrchestratorService;
import com.personalagent.orchestrator.service.PromptSnapshots;
import com.personalagent.orchestrator.service.RunningSessions;
import com.personalagent.orchestrator.service.SessionToolsResolver;
import com.personalagent.redis.dto.ChatSession;
import com.personalagent.redis.repository.ChatSessionRepository;
import com.personalagent.skill.dto.SkillSource;
import com.personalagent.skill.service.SkillCatalog;
import com.personalagent.tool.client.service.ClientToolGateway;
import com.personalagent.tool.service.ChangeTools;
import com.personalagent.ws.protocol.ApprovalResponse;
import com.personalagent.ws.protocol.ChatHistoryResultMessage;
import com.personalagent.ws.protocol.ChatListItem;
import com.personalagent.ws.protocol.ChatListResultMessage;
import com.personalagent.ws.protocol.ChatSendRequest;
import com.personalagent.ws.protocol.HostRegisteredMessage;
import com.personalagent.ws.protocol.SessionStartRequest;
import com.personalagent.ws.protocol.SessionStartedMessage;
import com.personalagent.ws.service.ChatNotifier;
import com.personalagent.ws.service.WsSender;
import com.personalagent.ws.service.WsSessionRegistry;
import com.personalagent.ws.support.ToolActivity;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** WebSocket 프로토콜 처리: session.start, host.register, chat.send, chat.cancel, approval.response, tool.result. */
@Component
public class AgentWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(AgentWebSocketHandler.class);
    private static final int SEND_TIME_LIMIT_MS = 10_000;
    private static final int SEND_BUFFER_LIMIT = 512 * 1024;
    private static final java.util.regex.Pattern WORKSPACE_KEY = java.util.regex.Pattern.compile("[0-9a-f]{16,64}");

    /** 연결 ID → 동시 전송 가능한 세션. */
    private final Map<String, WebSocketSession> connections = new ConcurrentHashMap<>();
    /** 연결 ID → 시작된 채팅 세션 문맥. */
    private final Map<String, SessionContext> contexts = new ConcurrentHashMap<>();

    private final ObjectMapper objectMapper;
    private final WsSessionRegistry registry;
    private final WsSender wsSender;
    private final ChatService chatService;
    private final ChatSessionRepository chatSessionRepository;
    private final ModelRouter modelRouter;
    private final OrchestratorService orchestratorService;
    private final ApprovalService approvalService;
    private final RunningSessions runningSessions;
    private final SessionToolsResolver sessionToolsResolver;
    private final ClientToolGateway clientToolGateway;
    private final ChangeTools changeTools;
    private final ChatLocks chatLocks;
    private final ExecutorService agentExecutor;
    private final TimeProvider time;
    private final AgentProperties props;
    private final HostRegistry hostRegistry;
    private final RequestClocks clocks;
    private final PromptSnapshots promptSnapshots;
    private final ChatNotifier chatNotifier;

    public AgentWebSocketHandler(ObjectMapper objectMapper, WsSessionRegistry registry, WsSender wsSender,
                                 ChatService chatService, ChatSessionRepository chatSessionRepository,
                                 ModelRouter modelRouter, OrchestratorService orchestratorService,
                                 ApprovalService approvalService, RunningSessions runningSessions,
                                 SessionToolsResolver sessionToolsResolver, ClientToolGateway clientToolGateway,
                                 ChangeTools changeTools, ChatLocks chatLocks,
                                 @Qualifier("agentExecutor") ExecutorService agentExecutor,
                                 TimeProvider time, AgentProperties props, HostRegistry hostRegistry,
                                 RequestClocks clocks, PromptSnapshots promptSnapshots, ChatNotifier chatNotifier) {
        this.chatNotifier = chatNotifier;
        this.objectMapper = objectMapper;
        this.registry = registry;
        this.wsSender = wsSender;
        this.chatService = chatService;
        this.chatSessionRepository = chatSessionRepository;
        this.modelRouter = modelRouter;
        this.orchestratorService = orchestratorService;
        this.approvalService = approvalService;
        this.runningSessions = runningSessions;
        this.sessionToolsResolver = sessionToolsResolver;
        this.clientToolGateway = clientToolGateway;
        this.changeTools = changeTools;
        this.chatLocks = chatLocks;
        this.agentExecutor = agentExecutor;
        this.time = time;
        this.props = props;
        this.hostRegistry = hostRegistry;
        this.clocks = clocks;
        this.promptSnapshots = promptSnapshots;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        connections.put(session.getId(),
                new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, SEND_BUFFER_LIMIT));
    }

    @Override
    protected void handleTextMessage(WebSocketSession raw, TextMessage message) {
        WebSocketSession ws = connections.getOrDefault(raw.getId(), raw);
        try {
            JsonNode node = parse(message.getPayload());
            String type = text(node, "type");
            if (type == null) {
                throw invalid("type이 필요합니다");
            }
            switch (type) {
                case "session.start" -> startSession(ws, new SessionStartRequest(
                        node.hasNonNull("chat_id") ? requireLong(node, "chat_id") : null, text(node, "model"),
                        parseClient(node.get("client"))), skills(node.get("client")));
                case "host.register" -> registerHost(ws, node);
                case "chat.send" -> {
                    String text = text(node, "text");
                    if (text == null || text.isBlank()) {
                        throw invalid("text가 필요합니다");
                    }
                    send(ws, new ChatSendRequest(text));
                }
                case "approval.response" -> {
                    JsonNode approved = node.get("approved");
                    if (text(node, "approval_id") == null || approved == null || !approved.isBoolean()) {
                        throw invalid("approval_id, approved가 필요합니다");
                    }
                    approve(ws, new ApprovalResponse(text(node, "approval_id"), approved.asBoolean()));
                }
                case "chat.list" -> listChats(ws, node);
                case "chat.history" -> sendHistory(ws, node);
                case "chat.cancel" -> runningSessions.cancel(requireContext(ws).sessionId());
                case "chat.steer" -> steer(ws, text(node, "text"));
                case "process.exited" -> processExited(ws, node);
                // 작업 호스트 연결은 대화 세션이 없으므로 연결에 매핑된 세션 id로 찾는다
                case "tool.result" -> clientToolGateway.complete(registry.sessionIdOf(ws)
                                .orElseThrow(() -> new AgentException(ErrorCode.SESSION_NOT_STARTED)),
                        text(node, "execution_id"), node);
                case "tool.check_result" -> clientToolGateway.completeCheck(registry.sessionIdOf(ws)
                                .orElseThrow(() -> new AgentException(ErrorCode.SESSION_NOT_STARTED)),
                        text(node, "check_id"), node);
                case "tool.approval_state" -> {
                    JsonNode asking = node.get("asking");
                    if (text(node, "execution_id") == null || asking == null || !asking.isBoolean()) {
                        throw invalid("execution_id, asking이 필요합니다");
                    }
                    clientToolGateway.approvalState(registry.sessionIdOf(ws)
                                    .orElseThrow(() -> new AgentException(ErrorCode.SESSION_NOT_STARTED)),
                            text(node, "execution_id"), asking.asBoolean());
                }
                default -> throw invalid("알 수 없는 type입니다: " + type);
            }
        } catch (AgentException e) {
            wsSender.error(ws, e.code(), e.getMessage());
        } catch (RuntimeException e) {
            log.warn("message handling failed", e);
            wsSender.error(ws, ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        connections.remove(session.getId());
        SessionContext ctx = contexts.remove(session.getId());
        registry.unregister(session).ifPresent(sessionId -> {
            // CLI 도구를 실행할 수 없으므로 cli 세션의 요청은 계속할 의미가 없다.
            // 대기 중 도구를 실패시키기 전에 취소해야 루프가 모델을 다시 호출하지 않는다
            if (ctx != null && ctx.client().isCli()) {
                runningSessions.cancel(sessionId);
            }
            approvalService.rejectAll(sessionId);
            clientToolGateway.failAll(sessionId, "CLIENT_DISCONNECTED", "CLI 연결이 끊어졌습니다");
            // 작업 호스트였으면 목록에서 뺀다. 진행 중인 MCP 작업은 계속한다 (재연결하면 같은 이름으로 이어짐)
            hostRegistry.unregister(sessionId);
        });
    }

    /**
     * session.start의 client·host.register의 skills: pa가 보낸 프로젝트 스킬 원문 (docs/design/memory-skills-design.md 5.2).
     * 개수·크기를 넘는 것은 버린다.
     */
    private static List<SkillSource> skills(JsonNode node) {
        JsonNode list = node == null ? null : node.get("skills");
        if (list == null || !list.isArray()) {
            return List.of();
        }
        List<SkillSource> out = new ArrayList<>();
        int total = 0;
        for (JsonNode s : list) {
            String dir = clean(text(s, "dir"));
            String content = text(s, "content");
            if (out.size() >= SkillCatalog.MAX_SKILLS || dir == null || content == null) {
                continue;
            }
            int bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes > SkillCatalog.MAX_SKILL_BYTES || total + bytes > SkillCatalog.MAX_TOTAL_BYTES) {
                continue;
            }
            total += bytes;
            out.add(new SkillSource(dir, content));
        }
        return out;
    }

    private void startSession(WebSocketSession ws, SessionStartRequest req, List<SkillSource> projectSkills) {
        if (contexts.containsKey(ws.getId()) || registry.sessionIdOf(ws).isPresent()) {
            throw new AgentException(ErrorCode.SESSION_ALREADY_STARTED);
        }
        String model = req.model() == null || req.model().isBlank() ? props.defaultModel() : req.model();
        if (!modelRouter.exists(model)) {
            throw new AgentException(ErrorCode.MODEL_NOT_FOUND, "등록되지 않은 모델입니다: " + model);
        }
        String userId = props.auth().userId();
        ClientInfo client = req.client();
        Chat chat = req.chatId() == null
                ? chatService.create(userId, client.type(), client.workspaceName(), client.workspaceKey())
                : chatService.get(req.chatId(), userId);

        String sessionId = UUID.randomUUID().toString();
        SessionContext ctx = new SessionContext(sessionId, chat.getPid(), userId, props.agentId(), model, client);
        chatSessionRepository.create(toChatSession(ctx));
        contexts.put(ws.getId(), ctx);
        registry.register(sessionId, ws, chat.getPid());
        // 기억·스킬 목록은 세션을 시작할 때 한 번 만들어 이 세션의 모든 요청에 같은 글자로 붙인다
        promptSnapshots.start(sessionId, client, client.isCli() ? projectSkills : List.of());
        List<String> clientTools = client.isCli() ? sessionToolsResolver.acceptedClientTools(client) : List.of();
        List<String> features = new ArrayList<>();
        if (client.isCli()) {
            features.add(SessionStartedMessage.FEATURE_APPROVAL_STATE);
            features.add(SessionStartedMessage.FEATURE_PROCESS_EXITED);
        }
        features.add(SessionStartedMessage.FEATURE_STEER);
        wsSender.sessionStarted(sessionId, chat.getPid(), model, clientTools, limits(), features);
    }

    /**
     * host.register: 작업 호스트(pa host) 등록 (설계서 mcp-host-design.md 3.1). 대화를 만들지 않는다.
     * 같은 이름·같은 폴더의 이전 연결은 CLIENT_REPLACED를 보내고 닫는다.
     */
    private void registerHost(WebSocketSession ws, JsonNode node) {
        if (contexts.containsKey(ws.getId()) || registry.sessionIdOf(ws).isPresent()) {
            throw new AgentException(ErrorCode.SESSION_ALREADY_STARTED);
        }
        requireProtocol(node);
        String name = text(node, "name");
        if (name == null || !HostRegistry.NAME.matcher(name).matches()) {
            throw invalid("name은 1~40자의 문자·숫자·'.'·'_'·'-'여야 합니다");
        }
        String approvalText = text(node, "approval");
        HostInfo.Approval approval = approvalText == null ? HostInfo.Approval.CALLER
                : HostInfo.Approval.parse(approvalText).orElseThrow(() -> invalid("approval은 caller 또는 local이어야 합니다"));
        JsonNode workspace = node.get("workspace");
        String key = text(workspace, "key");
        if (key == null || !WORKSPACE_KEY.matcher(key).matches()) {
            throw invalid("workspace.key가 필요합니다 (16~64자리 16진수)");
        }
        List<String> tools = sessionToolsResolver.acceptedClientTools(strings(node.get("tools")));
        if (tools.isEmpty()) {
            throw invalid("사용할 수 있는 도구가 없습니다");
        }
        String sessionId = UUID.randomUUID().toString();
        HostInfo host = new HostInfo(name, sessionId, clean(text(node, "version")), tools,
                clean(text(workspace, "name")), clean(text(workspace, "os")), clean(text(workspace, "shell")), key,
                approval, time.now(), features(node, HostInfo.FEATURE_TOOL_CHECK), skills(node));
        // 도구 실행이 바로 올 수 있으므로 연결 매핑을 먼저 하고, 이름이 겹쳐 거절되면 되돌린다
        registry.register(sessionId, ws);
        java.util.Optional<HostInfo> replaced;
        try {
            replaced = hostRegistry.register(host);
        } catch (AgentException e) {
            registry.unregister(ws);
            throw e;
        }
        wsSender.hostRegistered(sessionId, new HostRegisteredMessage(name, tools, approval.value(), limits(),
                List.of(SessionStartedMessage.FEATURE_APPROVAL_STATE, SessionStartedMessage.FEATURE_PROCESS_EXITED)));
        replaced.ifPresent(this::closeReplaced);
        log.info("host registered: {} (workspace={}, approval={}, tools={})", name, host.workspaceName(),
                approval.value(), tools);
    }

    /** 교체된 이전 호스트 연결에 알리고 닫는다. 그 연결은 재연결하지 않아야 한다. */
    private void closeReplaced(HostInfo old) {
        wsSender.error(old.sessionId(), ErrorCode.CLIENT_REPLACED, ErrorCode.CLIENT_REPLACED.defaultMessage());
        registry.find(old.sessionId()).ifPresent(oldWs -> {
            try {
                oldWs.close(CloseStatus.NORMAL.withReason("replaced"));
            } catch (java.io.IOException | RuntimeException e) {
                log.debug("close replaced host failed: {}", e.toString());
            }
        });
    }

    private static List<String> strings(JsonNode list) {
        List<String> result = new ArrayList<>();
        if (list != null && list.isArray()) {
            for (JsonNode t : list) {
                if (t.isString()) {
                    result.add(t.asString());
                }
            }
        }
        return result;
    }

    private void send(WebSocketSession ws, ChatSendRequest req) {
        SessionContext ctx = requireContext(ws);
        String sessionId = ctx.sessionId();
        // 같은 대화를 다른 연결(또는 MCP 작업)이 처리 중이면 이력이 섞이므로 거부
        if (!chatLocks.tryLock(ctx.chatId())) {
            throw new AgentException(ErrorCode.BUSY, "이 대화는 다른 곳에서 요청을 처리 중입니다");
        }
        if (!runningSessions.tryStart(sessionId)) {
            chatLocks.unlock(ctx.chatId());
            throw new AgentException(ErrorCode.BUSY);
        }
        try {
            touchSession(ctx);
            agentExecutor.submit(() -> runRequest(ctx, req.text()));
        } catch (RuntimeException e) {
            runningSessions.finish(sessionId);
            chatLocks.unlock(ctx.chatId());
            throw e;
        }
    }

    /**
     * chat.steer: 실행 중인 요청에 메시지를 끼워 넣는다 (loop-control-design.md 6장). 루프가 다음 모델 호출 전에 넣는다.
     * 실행 중이 아니면 STEER_NOT_APPLIED (요청의 끝과 구분하려고 별도 코드).
     */
    private void steer(WebSocketSession ws, String text) {
        if (text == null || text.isBlank()) {
            throw invalid("text가 필요합니다");
        }
        if (!runningSessions.steer(requireContext(ws).sessionId(), text.strip())) {
            throw new AgentException(ErrorCode.STEER_NOT_APPLIED,
                    "진행 중인 요청이 없어 끼워 넣지 못했습니다. 다시 보내세요: " + text.strip());
        }
    }

    /**
     * process.exited: pa(대화형·작업 호스트)의 백그라운드 명령이 끝남 (background-schedule-design.md 2.3).
     * 명령을 시작한 대화에 알림을 남기고, 보낸 연결을 뺀 그 대화의 연결에 보낸다.
     */
    private void processExited(WebSocketSession ws, JsonNode node) {
        String sessionId = registry.sessionIdOf(ws).orElseThrow(() -> new AgentException(ErrorCode.SESSION_NOT_STARTED));
        Long chatId = requireLong(node, "chat_id");
        chatService.get(chatId, props.auth().userId());   // 없는 대화면 CHAT_NOT_FOUND
        chatNotifier.notify(chatId, ChatNotifier.processExitedText(node), sessionId);
    }

    /** chat.list: 세션 없이도 가능 (토큰 인증은 핸드셰이크에서 완료). */
    private void listChats(WebSocketSession ws, JsonNode node) {
        String clientType = text(node, "client_type");
        if (clientType != null && !List.of(ClientInfo.WEB, ClientInfo.CLI, ClientInfo.MCP).contains(clientType)) {
            throw invalid("client_type은 web, cli, mcp 중 하나여야 합니다");
        }
        String workspaceKey = text(node, "workspace_key");
        int limit = node.hasNonNull("limit") ? requireLong(node, "limit").intValue() : ChatListQuery.DEFAULT_LIMIT;
        int offset = node.hasNonNull("offset") ? requireLong(node, "offset").intValue() : 0;
        String query = text(node, "query");
        ChatListResult result = chatService.list(props.auth().userId(), new ChatListQuery(clientType, workspaceKey,
                limit, offset, query == null || query.isBlank() ? null : query.strip()));
        wsSender.chatList(ws, new ChatListResultMessage(result.items().stream()
                .map(c -> new ChatListItem(c.chatId(), c.title(), c.clientType(), c.workspaceName(),
                        iso(c.createdAt()), iso(c.updatedAt()), c.messageCount(), c.running()))
                .toList(), result.hasMore()));
    }

    /** chat.history: 현재 세션 대화의 최근 이력. */
    private void sendHistory(WebSocketSession ws, JsonNode node) {
        SessionContext ctx = requireContext(ws);
        int limit = node.hasNonNull("limit") ? requireLong(node, "limit").intValue() : 10;
        List<HistoryItem> items = chatService.history(ctx.chatId(), ctx.userId(), limit);
        wsSender.chatHistory(ws, new ChatHistoryResultMessage(ctx.chatId(), items.stream()
                .map(h -> new ChatHistoryResultMessage.Item(h.role() == Role.USER ? "user" : "assistant", h.text(),
                        iso(h.createdAt())))
                .toList()));
    }

    private static String iso(java.time.OffsetDateTime t) {
        return t == null ? null : t.toString();
    }

    /** 요청 1건 실행. 요청 타임아웃(승인을 기다린 시간은 빼고)을 적용하고 결과·오류를 클라이언트에 전송한다. */
    private void runRequest(SessionContext ctx, String text) {
        String sessionId = ctx.sessionId();
        ToolActivity activity = new ToolActivity(changeTools::isChanging);
        Future<String> run = agentExecutor.submit(() -> orchestratorService.handle(ctx, text, activity));
        runningSessions.attach(sessionId, run);
        Runnable result = () -> { };
        List<String> leftover = List.of();
        try {
            String reply = clocks.await(sessionId, props.loop().requestTimeout(), run);
            result = () -> wsSender.reply(sessionId, ctx.chatId(), reply, activity);
        } catch (CancellationException e) {
            result = () -> wsSender.error(sessionId, ErrorCode.CANCELLED);
        } catch (TimeoutException e) {
            run.cancel(true);
            result = () -> wsSender.error(sessionId, ErrorCode.REQUEST_TIMEOUT);
        } catch (ExecutionException e) {
            ErrorCode code = ErrorCode.of(e.getCause());
            if (code == ErrorCode.INTERNAL_ERROR) {
                log.error("request failed: session={}", sessionId, e.getCause());
            }
            String message = ErrorCode.messageOf(e.getCause());
            result = () -> wsSender.error(sessionId, code, message);
        } catch (InterruptedException e) {
            run.cancel(true);
            Thread.currentThread().interrupt();
        } finally {
            // 결과를 보내기 전에 푼다. 결과를 받자마자 보낸 다음 요청이 BUSY가 되거나 목록에 "진행 중"으로 보이지 않게
            leftover = runningSessions.finish(sessionId);
            chatLocks.unlock(ctx.chatId());
        }
        result.run();
        if (!leftover.isEmpty()) {
            wsSender.error(sessionId, ErrorCode.STEER_NOT_APPLIED,
                    "끼워 넣은 메시지를 반영하지 못했습니다. 다시 보내세요: " + String.join(" / ", leftover));
        }
        try {
            touchSession(ctx);
        } catch (RuntimeException e) {
            log.warn("session touch failed: {}", e.toString());
        }
    }

    private void approve(WebSocketSession ws, ApprovalResponse res) {
        approvalService.complete(requireContext(ws).sessionId(), res.approvalId(), res.approved());
    }

    private SessionContext requireContext(WebSocketSession ws) {
        SessionContext ctx = contexts.get(ws.getId());
        if (ctx == null) {
            throw new AgentException(ErrorCode.SESSION_NOT_STARTED);
        }
        return ctx;
    }

    /** session.start의 client·host.register의 limits. */
    private SessionStartedMessage.Limits limits() {
        return new SessionStartedMessage.Limits(props.tools().maxOutputChars(),
                props.clientTools().approvalTimeout().toSeconds());
    }

    /** client.features·host.register의 features 중 이 서버가 아는 선택 기능 (알 수 없는 이름은 무시). */
    private static List<String> features(JsonNode node, String known) {
        return strings(node.get("features")).stream().filter(known::equals).toList();
    }

    private static void requireProtocol(JsonNode node) {
        JsonNode protocol = node.get("protocol");
        if (protocol == null || !protocol.isIntegralNumber() || protocol.asInt() != 2) {
            throw invalid("지원하지 않는 protocol입니다 (2 필요)");
        }
    }

    /** session.start의 client. 없거나 type=web이면 web 클라이언트, cli는 protocol 2만 허용한다. */
    private static ClientInfo parseClient(JsonNode node) {
        if (node == null || node.isNull()) {
            return ClientInfo.web();
        }
        if (!node.isObject()) {
            throw invalid("client는 객체여야 합니다");
        }
        String type = text(node, "type");
        if (type == null || ClientInfo.WEB.equals(type)) {
            return ClientInfo.web(features(node, ClientInfo.FEATURE_CHAT_DELTA));
        }
        if (!ClientInfo.CLI.equals(type)) {
            throw invalid("알 수 없는 client.type입니다: " + type);
        }
        requireProtocol(node);
        JsonNode workspace = node.get("workspace");
        String key = text(workspace, "key");
        return new ClientInfo(ClientInfo.CLI, clean(text(node, "version")), strings(node.get("tools")),
                clean(text(workspace, "name")), clean(text(workspace, "os")), clean(text(workspace, "shell")),
                key != null && WORKSPACE_KEY.matcher(key).matches() ? key : null,
                features(node, ClientInfo.FEATURE_CHAT_DELTA));
    }

    /** 클라이언트가 보낸 표시용 문자열: 제어 문자 제거, 100자 제한. */
    private static String clean(String s) {
        if (s == null) {
            return null;
        }
        String c = s.replaceAll("\\p{Cntrl}", "").strip();
        return c.length() <= 100 ? c : c.substring(0, 100);
    }

    /** 활동 기록. Redis 세션이 TTL로 만료되었으면 다시 만든다. */
    private void touchSession(SessionContext ctx) {
        if (chatSessionRepository.find(ctx.sessionId()).isEmpty()) {
            chatSessionRepository.create(toChatSession(ctx));
        }
        chatSessionRepository.touch(ctx.sessionId());
    }

    private ChatSession toChatSession(SessionContext ctx) {
        var now = time.now();
        return new ChatSession(ctx.sessionId(), ctx.chatId(), now, ctx.userId(), ctx.model(), ctx.agentId(), now);
    }


    private JsonNode parse(String payload) {
        try {
            JsonNode node = objectMapper.readTree(payload);
            if (node == null || !node.isObject()) {
                throw invalid("JSON 객체가 아닙니다");
            }
            return node;
        } catch (AgentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw invalid("JSON을 해석할 수 없습니다");
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode v = node.get(field);
        return v != null && v.isString() ? v.asString() : null;
    }

    private static Long requireLong(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (!v.isIntegralNumber() || !v.canConvertToLong()) {
            throw invalid(field + "는 정수여야 합니다");
        }
        return v.asLong();
    }

    private static AgentException invalid(String message) {
        return new AgentException(ErrorCode.INVALID_MESSAGE, message);
    }
}
