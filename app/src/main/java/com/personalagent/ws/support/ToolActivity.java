package com.personalagent.ws.support;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.RunObserver;
import com.personalagent.tool.support.ToolErrors;
import com.personalagent.ws.protocol.ToolChange;
import com.personalagent.ws.protocol.ToolFailure;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 요청 1건 동안 메인 루프가 실행한 도구를 모아, 모델 답변과 무관한 실제 결과(chat.reply의 tool_count·changes·tool_errors)를 만든다.
 * OrchestratorService의 관찰자로 쓴다 (worker 내부 도구는 보이지 않음).
 */
public class ToolActivity implements RunObserver {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int TARGET_LIMIT = 80;

    private final Predicate<String> changing;
    private final Map<String, ToolCallRequest> calls = new ConcurrentHashMap<>();
    private final List<ToolChange> changes = new CopyOnWriteArrayList<>();
    private final List<ToolFailure> failures = new CopyOnWriteArrayList<>();
    private final AtomicInteger count = new AtomicInteger();

    public ToolActivity(Predicate<String> changing) {
        this.changing = changing;
    }

    @Override
    public void accept(AgentMessage m) {
        if (m.role() == Role.ASSISTANT) {
            m.toolCalls().forEach(c -> calls.put(c.id(), c));
        } else if (m.role() == Role.TOOL) {
            count.incrementAndGet();
            ToolCallRequest call = calls.remove(m.toolCallId());
            var code = ToolErrors.codeOf(m.result());
            if (code.isPresent()) {
                failures.add(new ToolFailure(m.toolName(), code.get()));
            } else if (changing.test(m.toolName())) {
                changes.add(new ToolChange(m.toolName(), target(m.toolName(), call)));
            }
        }
    }

    /** 이번 요청의 도구 실행 횟수. */
    public int toolCount() {
        return count.get();
    }

    /** 실제로 실행된 변경 작업. */
    public List<ToolChange> changes() {
        return List.copyOf(changes);
    }

    /** 실행되지 않았거나 실패한 도구. */
    public List<ToolFailure> failures() {
        return List.copyOf(failures);
    }

    /** 표시용 대상: 파일 도구는 path, 명령은 command(ssh는 host 포함), worker는 "위임". */
    static String target(String name, ToolCallRequest call) {
        if (name.startsWith("worker_")) {
            return "위임";
        }
        if (call == null) {
            return "";
        }
        try {
            JsonNode args = JSON.readTree(call.argumentsJson());
            String t;
            if (args.hasNonNull("path")) {
                t = args.get("path").asString();
            } else if (args.hasNonNull("command")) {
                t = (args.hasNonNull("host") ? args.get("host").asString() + ": " : "") + args.get("command").asString();
            } else {
                t = "";
            }
            t = t.replaceAll("\\s+", " ").strip();
            return t.length() <= TARGET_LIMIT ? t : t.substring(0, TARGET_LIMIT) + "…";
        } catch (RuntimeException e) {
            return "";
        }
    }
}
