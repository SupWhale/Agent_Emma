package com.personalagent.orchestrator.service;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.personalagent.config.AgentProperties;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.orchestrator.dto.LoopSpec;

/**
 * 모델 호출 입력이 컨텍스트 크기 안에 들도록 이력을 줄인다. 원본 이력(DB·루프의 history)은 바꾸지 않고 사본을 돌려준다.
 * <p>
 * 추정 토큰이 contextSize × budgetRatio 이하면 그대로 두고, 넘으면 contextSize × trimTargetRatio까지 아래 순서로 줄인다.
 * <ol>
 *   <li>이전 대화(현재 요청 이전)의 도구 결과를 오래된 대화부터, 대화 단위로 생략 표시로 바꾼다</li>
 *   <li>그래도 넘으면 오래된 대화를 통째로 빼고, 남은 첫 사용자 메시지 앞에 뺀 대화의 요청·도구를 한 줄로 남긴다</li>
 *   <li>그래도 넘으면 현재 요청에서 최근 단계 이전의 도구 결과를 오래된 것부터 생략한다</li>
 *   <li>그래도 넘으면 최근 단계의 도구 결과를 앞부분만 남기고 자른다</li>
 * </ol>
 * 대화 단위로 줄여 생략 경계가 자주 움직이지 않게 한다 (llama-server의 프롬프트 캐시 재사용).
 * tool_call과 TOOL 결과의 짝은 항상 유지하고, 현재 요청의 사용자 메시지는 지우거나 자르지 않는다.
 */
@Component
public class ContextFitter {

    private static final Logger log = LoggerFactory.getLogger(ContextFitter.class);
    private static final int MESSAGE_OVERHEAD = 8;
    private static final int MIN_ELIDE_CHARS = 200;
    private static final double AGGRESSIVE_FACTOR = 0.5;
    /** 뺀 대화 기록 한 줄의 최대 글자 수, 요청 수, 요청 하나의 글자 수, 도구마다의 경로 수. */
    static final int NOTE_CHARS = 500;
    private static final int NOTE_REQUESTS = 5;
    private static final int NOTE_REQUEST_CHARS = 40;
    private static final int NOTE_PATHS = 3;
    private static final java.util.regex.Pattern PATH_ARG =
            java.util.regex.Pattern.compile("\"path\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private final AgentProperties props;

    public ContextFitter(AgentProperties props) {
        this.props = props;
    }

    /** 대략의 토큰 수. ASCII는 약 3.3자당 1토큰, 그 외(한글 등)는 1자당 1토큰으로 보수적으로 추정한다. */
    public static int estimateTokens(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        long ascii = 0;
        long other = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (cp < 0x80) {
                ascii++;
            } else {
                other++;
            }
            i += Character.charCount(cp);
        }
        return (int) ((ascii * 3 + 9) / 10 + other);   // ASCII 10자당 3토큰(올림) + 그 외 1자당 1토큰
    }

    static int estimate(AgentMessage m) {
        int t = MESSAGE_OVERHEAD + estimateTokens(m.text()) + estimateTokens(m.result());
        for (ToolCallRequest c : m.toolCalls()) {
            t += MESSAGE_OVERHEAD + estimateTokens(c.name()) + estimateTokens(c.argumentsJson());
        }
        return t;
    }

    static int estimate(ToolDefinition d) {
        return MESSAGE_OVERHEAD + estimateTokens(d.name()) + estimateTokens(d.description())
                + estimateTokens(d.inputSchemaJson());
    }

    /** 생략 표시로 바꾼 도구 결과. */
    static AgentMessage elide(AgentMessage tool) {
        int chars = tool.result() == null ? 0 : tool.result().length();
        return AgentMessage.tool(tool.toolCallId(), tool.toolName(),
                "[이전 도구 결과 생략 (원래 " + chars + "자). 필요하면 도구를 다시 실행하세요]");
    }

    /**
     * 모델에 보낼 이력. aggressive면 예산을 절반으로 줄인다 (모델 서버가 컨텍스트 초과로 거부한 뒤 재시도할 때).
     */
    public List<AgentMessage> fit(LoopSpec spec, List<AgentMessage> history, boolean aggressive) {
        int contextSize = props.findModel(spec.modelName())
                .map(AgentProperties.ModelConfig::contextSize)
                .orElse(AgentProperties.ModelConfig.DEFAULT_CONTEXT_SIZE);
        double factor = aggressive ? AGGRESSIVE_FACTOR : 1.0;
        int fixed = estimateTokens(spec.systemPrompt())
                + spec.tools().stream().mapToInt(ContextFitter::estimate).sum();
        int budget = (int) (contextSize * props.history().budgetRatio() * factor) - fixed;
        int target = (int) (contextSize * props.history().trimTargetRatio() * factor) - fixed;

        List<AgentMessage> work = new ArrayList<>(history);
        int before = total(work);
        if (!aggressive && before <= budget) {
            return work;
        }
        reduce(work, Math.max(0, target));
        log.info("history trimmed: ~{} → ~{} tokens (context {}, fixed ~{}, {})",
                before, total(work), contextSize, fixed, aggressive ? "aggressive" : "normal");
        return work;
    }

    private static void reduce(List<AgentMessage> work, int target) {
        // 1. 이전 대화들의 도구 결과를 오래된 대화부터 대화 단위로 생략
        int current = lastUserIndex(work);
        for (int turnStart = 0; turnStart < current && total(work) > target; ) {
            int next = nextUserIndex(work, turnStart);
            elideRange(work, turnStart, next);
            turnStart = next;
        }
        // 2. 오래된 대화를 통째로 제거 (현재 요청은 남김). 뺀 대화는 남은 첫 사용자 메시지 앞에 한 줄로 기록
        // 빼기 시작하면 기록 자리(최대 NOTE_CHARS자 ≤ 같은 토큰 수)만큼 더 비운다
        List<AgentMessage> removed = new ArrayList<>();
        int removedTurns = 0;
        while (total(work) > target - (removedTurns > 0 ? NOTE_CHARS + 10 : 0)) {
            current = lastUserIndex(work);
            if (current <= 0) {
                break;
            }
            int next = nextUserIndex(work, 0);
            removed.addAll(work.subList(0, next));
            removedTurns++;
            work.subList(0, next).clear();
        }
        if (removedTurns > 0) {
            prependNote(work, omittedNote(removed, removedTurns));
        }
        // 3. 현재 요청 안에서 최근 단계 이전의 도구 결과를 오래된 것부터 생략
        int lastAssistant = lastIndexOf(work, Role.ASSISTANT);
        for (int i = 0; i < lastAssistant && total(work) > target; i++) {
            elideAt(work, i);
        }
        // 4. 최근 단계의 도구 결과를 앞부분만 남기고 자름
        if (total(work) > target) {
            truncateLatestResults(work, lastAssistant + 1, target);
        }
    }

    /**
     * 뺀 대화의 기록 (모델 없이): 사용자 요청 앞부분(최근 것부터)과 도구 이름별 횟수, 파일 도구는 경로.
     * 예: [앞의 대화 3개는 컨텍스트 한도로 뺐습니다. 요청: "…", "…" · 도구: file_edit 2회(a.py), shell_exec 1회]
     */
    static String omittedNote(List<AgentMessage> removed, int turns) {
        List<String> requests = new ArrayList<>();
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        java.util.Map<String, java.util.Set<String>> paths = new java.util.LinkedHashMap<>();
        for (AgentMessage m : removed) {
            if (m.role() == Role.USER && m.text() != null && !m.text().isBlank()) {
                String t = m.text().replaceAll("\\s+", " ").strip();
                requests.add(0, "\"" + (t.length() <= NOTE_REQUEST_CHARS ? t : t.substring(0, NOTE_REQUEST_CHARS) + "…") + "\"");
            }
            for (ToolCallRequest c : m.toolCalls()) {
                counts.merge(c.name(), 1, Integer::sum);
                java.util.regex.Matcher pm = c.argumentsJson() == null ? null : PATH_ARG.matcher(c.argumentsJson());
                if (c.name().startsWith("file_") && pm != null && pm.find()) {
                    java.util.Set<String> set = paths.computeIfAbsent(c.name(), k -> new java.util.LinkedHashSet<>());
                    if (set.size() < NOTE_PATHS) {
                        set.add(pm.group(1).replace("\\\\", "\\"));
                    }
                }
            }
        }
        StringBuilder sb = new StringBuilder("[앞의 대화 ").append(turns).append("개는 컨텍스트 한도로 뺐습니다.");
        if (!requests.isEmpty()) {
            sb.append(" 요청: ").append(String.join(", ", requests.subList(0, Math.min(NOTE_REQUESTS, requests.size()))));
        }
        if (!counts.isEmpty()) {
            List<String> tools = new ArrayList<>();
            counts.forEach((name, n) -> {
                java.util.Set<String> p = paths.get(name);
                tools.add(name + " " + n + "회" + (p == null || p.isEmpty() ? "" : "(" + String.join(", ", p) + ")"));
            });
            sb.append(" · 도구: ").append(String.join(", ", tools));
        }
        String note = sb.append(']').toString();
        return note.length() <= NOTE_CHARS ? note : note.substring(0, NOTE_CHARS - 2) + "…]";
    }

    /** 남은 첫 사용자 메시지 앞에 기록을 붙인다 (따로 메시지를 끼우면 같은 역할이 연달아 올 수 있음). */
    private static void prependNote(List<AgentMessage> work, String note) {
        for (int i = 0; i < work.size(); i++) {
            AgentMessage m = work.get(i);
            if (m.role() == Role.USER) {
                work.set(i, AgentMessage.user(note + "\n\n" + (m.text() == null ? "" : m.text())));
                return;
            }
        }
    }

    private static void elideRange(List<AgentMessage> work, int from, int to) {
        for (int i = from; i < to; i++) {
            elideAt(work, i);
        }
    }

    private static void elideAt(List<AgentMessage> work, int i) {
        AgentMessage m = work.get(i);
        if (m.role() == Role.TOOL && m.result() != null && m.result().length() > MIN_ELIDE_CHARS
                && !m.result().startsWith("[이전 도구 결과 생략")) {
            work.set(i, elide(m));
        }
    }

    private static void truncateLatestResults(List<AgentMessage> work, int from, int target) {
        List<Integer> tools = new ArrayList<>();
        int latestTokens = 0;
        for (int i = Math.max(0, from); i < work.size(); i++) {
            if (work.get(i).role() == Role.TOOL) {
                tools.add(i);
                latestTokens += estimate(work.get(i));
            }
        }
        if (tools.isEmpty()) {
            return;
        }
        int others = total(work) - latestTokens;
        int perTool = Math.max(50, (target - others) / tools.size());
        for (int i : tools) {
            AgentMessage m = work.get(i);
            String result = m.result() == null ? "" : m.result();
            if (estimate(m) > perTool) {
                int keepChars = Math.max(100, perTool);   // 추정상 1자 ≤ 1토큰이므로 예산을 넘지 않음
                if (keepChars < result.length()) {
                    work.set(i, AgentMessage.tool(m.toolCallId(), m.toolName(),
                            result.substring(0, keepChars) + "\n...[컨텍스트 한도로 " + (result.length() - keepChars)
                                    + "자 생략]"));
                }
            }
        }
    }

    static int total(List<AgentMessage> messages) {
        return messages.stream().mapToInt(ContextFitter::estimate).sum();
    }

    private static int lastUserIndex(List<AgentMessage> work) {
        return lastIndexOf(work, Role.USER);
    }

    private static int lastIndexOf(List<AgentMessage> work, Role role) {
        for (int i = work.size() - 1; i >= 0; i--) {
            if (work.get(i).role() == role) {
                return i;
            }
        }
        return -1;
    }

    /** from 다음의 첫 USER 위치. 없으면 목록 끝. */
    private static int nextUserIndex(List<AgentMessage> work, int from) {
        for (int i = from + 1; i < work.size(); i++) {
            if (work.get(i).role() == Role.USER) {
                return i;
            }
        }
        return work.size();
    }
}
