package com.personalagent.mcp.support;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.personalagent.mcp.dto.McpTaskSpec;
import com.personalagent.mcp.dto.McpTaskStatus;
import com.personalagent.mcp.service.McpTask;
import com.personalagent.tool.dto.ShellResult;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * MCP 작업 상태 변환: 메모리 사본 → Redis Hash, Redis Hash → 도구 응답(JSON 객체).
 * 응답 필드 이름은 설계서 4.3의 작업 결과 형식을 따른다.
 */
@Component
public class McpTaskCodec {

    /** Redis에 저장하는 지시문 길이. */
    static final int INSTRUCTION_CHARS = 2000;

    private static final TypeReference<List<Map<String, Object>>> LIST_OF_MAPS = new TypeReference<>() {
    };
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {
    };
    /** Redis에만 두는 출력 끝부분 (응답에는 output·stderr로 줄 수만큼). */
    private static final String STDOUT_TAIL = "stdout_tail";
    private static final String STDERR_TAIL = "stderr_tail";

    private final ObjectMapper objectMapper;

    public McpTaskCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 재시작 후 이어 실행할 요청 → JSON. */
    public String specJson(McpTaskSpec spec) {
        return objectMapper.writeValueAsString(spec);
    }

    public McpTaskSpec spec(String json) {
        return objectMapper.readValue(json, McpTaskSpec.class);
    }

    /** 메모리 사본 → Redis Hash. 없는 값은 빈 문자열. */
    public Map<String, String> toHash(McpTask.Snapshot s) {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("task_id", s.taskId());
        h.put("status", s.status().value());
        h.put("chat_id", String.valueOf(s.chatId()));
        h.put("instruction", s.instruction().length() <= INSTRUCTION_CHARS ? s.instruction()
                : s.instruction().substring(0, INSTRUCTION_CHARS));
        h.put("created_dt", str(s.createdAt()));
        h.put("started_dt", str(s.startedAt()));
        h.put("finished_dt", str(s.finishedAt()));
        h.put("result", nz(s.result()));
        h.put("error_code", nz(s.errorCode()));
        h.put("error_message", nz(s.errorMessage()));
        h.put("tool_calls", json(s.toolCalls().stream().map(McpTaskCodec::toolCall).toList()));
        h.put("pending_approval", s.pendingApproval() == null ? "" : json(pending(s.pendingApproval())));
        h.put("approvals", json(s.approvals().stream().map(McpTaskCodec::approval).toList()));
        h.put("progress", s.progress() == null ? "" : json(progress(s.progress())));
        h.put("client", nz(s.client()));
        h.put("unexecuted_commands", json(s.unexecutedCommands()));
        h.put("output_tail_lines", String.valueOf(s.outputTailLines()));
        return h;
    }

    /** 응답의 cursor 형식: {@code "<tool_calls 개수>.<approvals 개수>"}. */
    public static final java.util.regex.Pattern CURSOR = java.util.regex.Pattern.compile("(\\d{1,6})\\.(\\d{1,6})");

    /** Redis Hash → 도구 응답 (전체 기록). */
    public Map<String, Object> toView(Map<String, String> h) {
        return toView(h, null);
    }

    public Map<String, Object> toView(Map<String, String> h, String since) {
        return toView(h, since, null);
    }

    /**
     * Redis Hash → 도구 응답. error·result·pending_approval·시각은 값이 있을 때만 넣는다.
     * since(이전 응답의 cursor)를 주면 tool_calls·approvals에 그 뒤에 생긴 것만 담는다.
     *
     * @param tailLines 셸 도구의 출력 끝 몇 줄을 tool_calls에 담을지. null이면 작업을 맡길 때 정한 값
     */
    public Map<String, Object> toView(Map<String, String> h, String since, Integer tailLines) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("task_id", h.get("task_id"));
        v.put("status", h.get("status"));
        v.put("chat_id", parseLong(h.get("chat_id")));
        putIfPresent(v, "client", h.get("client"));
        putIfPresent(v, "result", h.get("result"));
        if (present(h.get("error_code"))) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", h.get("error_code"));
            error.put("message", nz(h.get("error_message")));
            v.put("error", error);
        }
        List<Map<String, Object>> toolCalls = present(h.get("tool_calls"))
                ? objectMapper.readValue(h.get("tool_calls"), LIST_OF_MAPS) : List.of();
        List<Map<String, Object>> approvals = present(h.get("approvals"))
                ? objectMapper.readValue(h.get("approvals"), LIST_OF_MAPS) : List.of();
        int toolCount = toolCalls.size();
        int approvalCount = approvals.size();
        java.util.regex.Matcher cursor = since == null ? null : CURSOR.matcher(since);
        if (cursor != null && cursor.matches()) {
            toolCalls = toolCalls.subList(Math.min(Integer.parseInt(cursor.group(1)), toolCount), toolCount);
            approvals = approvals.subList(Math.min(Integer.parseInt(cursor.group(2)), approvalCount), approvalCount);
        }
        int lines = tailLines != null ? tailLines : parseInt(h.get("output_tail_lines"));
        v.put("tool_calls", toolCalls.stream().map(c -> toolCallView(c, lines)).toList());
        if (present(h.get("pending_approval"))) {
            v.put("pending_approval", objectMapper.readValue(h.get("pending_approval"), MAP));
        }
        v.put("approvals", approvals);
        v.put("cursor", toolCount + "." + approvalCount);
        // 부르지 않은 명령은 끝난 뒤에만 (실행 중에는 아직 부르지 않은 것일 뿐)
        String status = h.get("status");
        if (McpTaskStatus.parse(status).map(McpTaskStatus::isFinal).orElse(false)
                && present(h.get("unexecuted_commands"))) {
            List<String> missing = objectMapper.readValue(h.get("unexecuted_commands"), STRINGS);
            if (!missing.isEmpty()) {
                v.put("unexecuted_commands", missing);
            }
        }
        // 진행 정보는 실행 중일 때만 (끝난 작업에는 의미가 없음)
        if (present(h.get("progress")) && (McpTaskStatus.RUNNING.value().equals(status)
                || McpTaskStatus.WAITING_APPROVAL.value().equals(status))) {
            v.put("progress", objectMapper.readValue(h.get("progress"), MAP));
        }
        putIfPresent(v, "created_at", h.get("created_dt"));
        putIfPresent(v, "started_at", h.get("started_dt"));
        putIfPresent(v, "finished_at", h.get("finished_dt"));
        return v;
    }

    /** 저장한 도구 기록 → 응답. 출력 끝부분은 lines줄만 output·stderr로 담는다. */
    private static Map<String, Object> toolCallView(Map<String, Object> stored, int lines) {
        Map<String, Object> m = new LinkedHashMap<>(stored);
        Object out = m.remove(STDOUT_TAIL);
        Object err = m.remove(STDERR_TAIL);
        Object approval = m.remove("approval");
        if (lines > 0) {
            if (out instanceof String s) {
                m.put("output", ShellResult.lastLines(s, lines, McpTask.STORED_TAIL_CHARS));
            }
            if (err instanceof String s && !s.isEmpty()) {
                m.put("stderr", ShellResult.lastLines(s, lines, McpTask.STORED_TAIL_CHARS));
            }
        }
        if (approval != null) {
            m.put("approval", approval);
        }
        return m;
    }

    private static Map<String, Object> progress(McpTask.Progress p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("phase", p.phase());
        if (p.tool() != null) {
            m.put("tool", p.tool());
        }
        m.put("output_chars", p.outputChars());
        m.put("model_calls", p.modelCalls());
        if (p.maxSteps() > 0) {
            m.put("step", p.step());
            m.put("max_steps", p.maxSteps());
        }
        if (p.preview() != null && !p.preview().isBlank()) {
            m.put("preview", p.preview());
        }
        m.put("updated_at", str(p.updatedAt()));
        return m;
    }

    private static Map<String, Object> toolCall(McpTask.ToolCallRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", r.name());
        m.put("ok", r.ok());
        if (r.error() != null) {
            m.put("error", r.error());
        }
        putIfNotNull(m, "cmd", r.cmd());
        putIfNotNull(m, "exit_code", r.exitCode());
        putIfNotNull(m, "output_chars", r.outputChars());
        putIfNotNull(m, "output_file", r.outputFile());
        putIfNotNull(m, STDOUT_TAIL, r.stdoutTail());
        putIfNotNull(m, STDERR_TAIL, r.stderrTail());
        putIfNotNull(m, "approval", r.approval());
        return m;
    }

    private static void putIfNotNull(Map<String, Object> m, String key, Object value) {
        if (value != null) {
            m.put(key, value);
        }
    }

    private static Map<String, Object> pending(McpTask.PendingApproval p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approval_id", p.approvalId());
        m.put("tool_name", p.toolName());
        m.put("arguments", p.arguments());
        m.put("arguments_truncated", p.argumentsTruncated());
        if (p.diff() != null) {
            m.put("diff", p.diff());
            if (p.diffTruncated()) {
                m.put("diff_truncated", true);
            }
        }
        if (!p.warnings().isEmpty()) {
            m.put("warnings", p.warnings());
        }
        m.put("requested_at", str(p.requestedAt()));
        m.put("expires_at", str(p.expiresAt()));
        return m;
    }

    private static Map<String, Object> approval(McpTask.ApprovalRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("approval_id", r.approvalId());
        m.put("tool_name", r.toolName());
        m.put("approved", r.approved());
        if (r.reason() != null && !r.reason().isBlank()) {
            m.put("reason", r.reason());
        }
        m.put("decided_by", r.decidedBy());
        if (r.retry()) {
            m.put("retry", true);
        }
        m.put("decided_at", str(r.decidedAt()));
        return m;
    }

    private String json(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    private static String str(OffsetDateTime t) {
        return t == null ? "" : t.toString();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static boolean present(String s) {
        return s != null && !s.isEmpty();
    }

    private static void putIfPresent(Map<String, Object> v, String key, String value) {
        if (present(value)) {
            v.put(key, value);
        }
    }

    private static int parseInt(String s) {
        try {
            return present(s) ? Integer.parseInt(s) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Long parseLong(String s) {
        try {
            return present(s) ? Long.valueOf(s) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
