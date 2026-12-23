package com.personalagent.tool.client.service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.personalagent.common.support.RequestClocks;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.tool.client.dto.ClientToolSpec;
import com.personalagent.tool.dto.ToolPreview;
import com.personalagent.tool.support.ToolErrors;
import com.personalagent.ws.service.WsSender;
import com.personalagent.ws.service.WsSessionRegistry;

import tools.jackson.databind.JsonNode;

/**
 * CLI에 로컬 도구 실행을 요청하고 결과를 기다린다. 예외를 던지지 않고 결과 또는 ToolErrors JSON을 반환한다.
 * 위험 도구의 승인은 CLI가 로컬에서 받으므로, timeout_sec에 승인 대기 시간을 더해 보낸다.
 * CLI가 승인을 묻는 동안(tool.approval_state)에는 그 실행을 요청한 세션의 제한 시간 시계를 멈춘다.
 */
@Service
public class ClientToolGateway {

    private static final Logger log = LoggerFactory.getLogger(ClientToolGateway.class);
    private static final Pattern ERROR_CODE = Pattern.compile("[A-Z_]{1,32}");

    /** tool.check 응답을 기다리는 최대 시간 (CLI의 PowerShell 구문 검사 15초 + 여유). */
    static final Duration CHECK_TIMEOUT = Duration.ofSeconds(20);
    private static final int MAX_WARNINGS = 10;
    private static final int MAX_WARNING_CHARS = 300;

    /**
     * 대기 중인 실행. sessionId: 도구를 실행하는 연결, owner: 실행을 요청한 세션(시계의 주인),
     * asking: CLI가 승인을 묻는 중인지 (시계를 멈춘 상태), done: 대기가 끝남 (늦게 온 asking은 무시).
     */
    private static final class Pending {
        final String sessionId;
        final String owner;
        final CompletableFuture<String> future = new CompletableFuture<>();
        boolean asking;
        boolean done;

        Pending(String sessionId, String owner) {
            this.sessionId = sessionId;
            this.owner = owner;
        }
    }

    private record PendingCheck(String sessionId, CompletableFuture<Check> future) {}

    /**
     * tool.check 결과. error가 있으면(ToolErrors JSON) 실행해도 실패할 작업이라 승인을 묻지 않고 모델에 돌려준다.
     * 아니면 preview(diff·경고·읽기 전용 여부)를 승인 요청에 붙인다.
     */
    public record Check(String error, ToolPreview preview) {

        static Check failed(String error) {
            return new Check(error, null);
        }

        /** 확인하지 못함: 미리보기 없이(경고만) 승인을 요청한다. */
        static Check unknown(String why) {
            return new Check(null, new ToolPreview(null, false, List.of(why), null));
        }
    }

    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, PendingCheck> checks = new ConcurrentHashMap<>();
    private final WsSessionRegistry registry;
    private final WsSender wsSender;
    private final RequestClocks clocks;
    private final Duration responseGrace;
    private final Duration approvalTimeout;

    public ClientToolGateway(WsSessionRegistry registry, WsSender wsSender, RequestClocks clocks, AgentProperties props) {
        this.registry = registry;
        this.wsSender = wsSender;
        this.clocks = clocks;
        this.responseGrace = props.clientTools().responseGrace();
        this.approvalTimeout = props.clientTools().approvalTimeout();
    }

    /** 로컬 도구 실행 요청 후 결과 대기. */
    public String execute(String sessionId, ClientToolSpec spec, ToolCallRequest call) {
        return execute(sessionId, spec, call, false);
    }

    /**
     * 로컬 도구 실행 요청 후 결과 대기.
     *
     * @param sessionId   도구를 실행할 연결 (CLI 세션 또는 작업 호스트)
     * @param preApproved 위험 도구를 서버가 이미 승인받았으면 true. 로컬 승인 대기 시간을 더하지 않는다
     */
    public String execute(String sessionId, ClientToolSpec spec, ToolCallRequest call, boolean preApproved) {
        return execute(sessionId, spec, call, preApproved, spec.timeout());
    }

    /**
     * 로컬 도구 실행 요청 후 결과 대기.
     *
     * @param timeout 이 호출의 실행 제한 시간 (shell_exec의 timeout_sec를 반영한 값). 로컬 승인이면 승인 대기 시간을 더한다
     */
    public String execute(String sessionId, ClientToolSpec spec, ToolCallRequest call, boolean preApproved,
                          Duration timeout) {
        return execute(sessionId, sessionId, spec, call, preApproved, timeout);
    }

    /**
     * 로컬 도구 실행 요청 후 결과 대기.
     *
     * @param owner 실행을 요청한 세션 (CLI 세션이면 sessionId와 같고, 작업 호스트면 MCP 작업 세션). 승인을 묻는 동안 이 세션의 시계를 멈춘다
     */
    public String execute(String sessionId, String owner, ClientToolSpec spec, ToolCallRequest call,
                          boolean preApproved, Duration timeout) {
        if (!registry.isConnected(sessionId)) {
            return ToolErrors.of("CLIENT_DISCONNECTED", "CLI 연결이 없습니다");
        }
        Duration limit = spec.dangerous() && !preApproved ? timeout.plus(approvalTimeout) : timeout;
        long timeoutSec = Math.max(1, (limit.toMillis() + 999) / 1000);
        String executionId = UUID.randomUUID().toString();
        Pending p = new Pending(sessionId, owner);
        CompletableFuture<String> future = p.future;
        pending.put(executionId, p);
        try {
            wsSender.toolExecute(sessionId, executionId, spec.name(), call.argumentsJson(), spec.dangerous(),
                    timeoutSec, preApproved);
            return future.get(timeoutSec * 1000 + responseGrace.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            wsSender.toolCancel(sessionId, executionId);
            return ToolErrors.of("CLIENT_TIMEOUT", spec.name() + " 실행 결과를 받지 못했습니다");
        } catch (ExecutionException e) {
            return ToolErrors.of("FAILED", String.valueOf(e.getCause().getMessage()));
        } catch (InterruptedException e) {
            wsSender.toolCancel(sessionId, executionId);
            Thread.currentThread().interrupt();
            return ToolErrors.of("INTERRUPTED", "실행이 중단되었습니다");
        } finally {
            pending.remove(executionId);
            synchronized (p) {
                // 묻는 중에 끝났으면(연결 끊김·시간 초과) 시계를 다시 움직인다
                p.done = true;
                if (p.asking) {
                    p.asking = false;
                    clocks.resume(p.owner);
                }
            }
        }
    }

    /**
     * tool.approval_state 처리: CLI가 승인을 묻기 시작하면(asking) 실행을 요청한 세션의 시계를 멈추고, 답을 받으면 푼다.
     * 이 연결의 대기 중 실행이 아니면 무시한다.
     */
    public void approvalState(String sessionId, String executionId, boolean asking) {
        Pending p = executionId == null ? null : pending.get(executionId);
        if (p == null || !p.sessionId.equals(sessionId)) {
            log.debug("ignore tool.approval_state: unknown execution {}", executionId);
            return;
        }
        approvalState(p, asking);
    }

    private void approvalState(Pending p, boolean asking) {
        synchronized (p) {
            if (p.done || p.asking == asking) {
                return;
            }
            p.asking = asking;
            if (asking) {
                clocks.pause(p.owner);
            } else {
                clocks.resume(p.owner);
            }
        }
    }

    /**
     * 위험 도구를 실행하지 않고 미리 확인한다 (작업 호스트의 tool.check). 연결이 없으면 CLIENT_DISCONNECTED 오류,
     * 시간 안에 답이 없으면 미리보기 없이 승인을 요청하도록 경고만 담아 돌려준다.
     */
    public Check check(String sessionId, ClientToolSpec spec, ToolCallRequest call) {
        if (!registry.isConnected(sessionId)) {
            return Check.failed(ToolErrors.of("CLIENT_DISCONNECTED", "CLI 연결이 없습니다"));
        }
        String checkId = UUID.randomUUID().toString();
        CompletableFuture<Check> future = new CompletableFuture<>();
        checks.put(checkId, new PendingCheck(sessionId, future));
        try {
            wsSender.toolCheck(sessionId, checkId, spec.name(), call.argumentsJson());
            return future.get(CHECK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return Check.unknown("PC에서 미리 확인한 결과를 받지 못해 diff·검사 없이 승인을 요청합니다");
        } catch (ExecutionException e) {
            return Check.unknown("미리 확인하지 못했습니다: " + e.getCause().getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Check.failed(ToolErrors.of("INTERRUPTED", "실행이 중단되었습니다"));
        } finally {
            checks.remove(checkId);
        }
    }

    /** tool.check_result 처리. 이 세션의 대기 중 확인이 아니거나 형식이 맞지 않으면 무시한다. */
    public void completeCheck(String sessionId, String checkId, JsonNode message) {
        PendingCheck p = checkId == null ? null : checks.get(checkId);
        if (p == null || !p.sessionId().equals(sessionId)) {
            log.debug("ignore tool.check_result: unknown check {}", checkId);
            return;
        }
        JsonNode result = message.get("result");
        JsonNode error = message.get("error");
        if (error != null && error.isObject()) {
            String code = text(error, "code");
            String msg = text(error, "message");
            p.future().complete(Check.failed(ToolErrors.of(
                    code != null && ERROR_CODE.matcher(code).matches() ? code : "FAILED",
                    (msg == null ? "" : msg) + " (승인 요청 전에 PC에서 확인해 걸렸고, 실행하지 않았습니다)")));
        } else if (result != null && result.isObject()) {
            String diff = text(result, "diff");
            List<String> warnings = new java.util.ArrayList<>();
            JsonNode list = result.get("warnings");
            if (list != null && list.isArray()) {
                for (JsonNode w : list) {
                    if (w.isString() && warnings.size() < MAX_WARNINGS) {
                        String t = w.asString();
                        warnings.add(t.length() <= MAX_WARNING_CHARS ? t : t.substring(0, MAX_WARNING_CHARS) + "…");
                    }
                }
            }
            JsonNode truncated = result.get("diff_truncated");
            JsonNode readOnly = result.get("read_only");
            JsonNode always = result.get("always_allowed");
            boolean alwaysAllowed = always != null && always.isBoolean() && always.asBoolean();
            ToolPreview preview = diff == null
                    ? new ToolPreview(null, false, warnings,
                            readOnly != null && readOnly.isBoolean() ? readOnly.asBoolean() : null, alwaysAllowed)
                    : ToolPreview.ofDiff(diff, warnings);
            if (diff != null && truncated != null && truncated.asBoolean(false) && !preview.diffTruncated()) {
                preview = new ToolPreview(preview.diff(), true, preview.warnings(), null);
            }
            p.future().complete(new Check(null, preview));
        } else {
            log.debug("ignore malformed tool.check_result {}", checkId);
        }
    }

    /**
     * tool.result 처리. 이 세션의 대기 중 실행이 아니거나 형식이 맞지 않으면 무시한다.
     * error.code는 영문 대문자·밑줄 32자 이내만 허용하고, 아니면 FAILED로 바꾼다.
     */
    public void complete(String sessionId, String executionId, JsonNode message) {
        Pending p = executionId == null ? null : pending.get(executionId);
        if (p == null || !p.sessionId.equals(sessionId)) {
            log.debug("ignore tool.result: unknown execution {}", executionId);
            return;
        }
        JsonNode result = message.get("result");
        JsonNode error = message.get("error");
        if (result != null && result.isString()) {
            p.future.complete(result.asString());
        } else if (error != null && error.isObject()) {
            String code = text(error, "code");
            String msg = text(error, "message");
            p.future.complete(ToolErrors.of(code != null && ERROR_CODE.matcher(code).matches() ? code : "FAILED",
                    msg == null ? "" : msg));
        } else {
            log.debug("ignore malformed tool.result {}", executionId);
        }
    }

    /** 세션의 대기 중 실행·확인을 모두 오류로 끝낸다 (연결 종료). */
    public void failAll(String sessionId, String code, String message) {
        pending.values().stream()
                .filter(p -> p.sessionId.equals(sessionId))
                .forEach(p -> p.future.complete(ToolErrors.of(code, message)));
        checks.values().stream()
                .filter(p -> p.sessionId().equals(sessionId))
                .forEach(p -> p.future().complete(Check.failed(ToolErrors.of(code, message))));
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isString() ? v.asString() : null;
    }
}
