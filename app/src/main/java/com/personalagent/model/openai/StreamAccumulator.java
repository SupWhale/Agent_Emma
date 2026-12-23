package com.personalagent.model.openai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.openai.core.JsonValue;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.personalagent.model.dto.ModelProgress.Phase;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.support.ToolCallMarkup;

/**
 * 스트림 청크를 모아 응답 1건을 만든다. 도구 호출은 index별로 이름·id·인자 조각을 모은다.
 * openai-java의 ChatCompletionAccumulator 대신 직접 모으는 이유: 청크마다 단계·글자 수를 알아야 하고,
 * llama-server가 index를 빼먹는 등 형식이 조금 달라도 견디게 하기 위함.
 */
final class StreamAccumulator {

    private static final class ToolCallParts {
        String id;
        String name;
        final StringBuilder arguments = new StringBuilder();
    }

    private final StringBuilder text = new StringBuilder();
    /** 받은 생각·답변·도구 인자의 끝부분 (진행 미리보기). */
    private final StringBuilder recent = new StringBuilder();
    private final Map<Long, ToolCallParts> toolCalls = new LinkedHashMap<>();
    private ToolCallParts lastToolCall;
    private long chars;
    private Phase phase = Phase.PROMPT;
    private String toolName;
    private String finishReason;
    private boolean received;
    private Long promptTokens;
    private Long outputTokens;

    /** 청크 1개를 반영하고 새로 받은 답변 텍스트를 돌려준다 (없으면 빈 문자열). */
    @SuppressWarnings("unchecked")   // JsonValue.asString()이 Java에서 raw Optional로 보인다
    String add(ChatCompletionChunk chunk) {
        received = true;
        chunk.usage().ifPresent(u -> {
            promptTokens = u.promptTokens();
            outputTokens = u.completionTokens();
        });
        StringBuilder textDelta = new StringBuilder();
        for (ChatCompletionChunk.Choice choice : chunk.choices()) {
            if (choice._index().asKnown().orElse(0L) != 0L) {
                continue;   // n=1만 요청한다
            }
            ChatCompletionChunk.Choice.Delta delta = choice.delta();
            JsonValue reasoning = delta._additionalProperties().get("reasoning_content");
            String reasoningText = null;
            if (reasoning != null) {
                Object value = reasoning.asString().orElse(null);
                reasoningText = value instanceof String str ? str : null;
            }
            if (reasoningText != null && !reasoningText.isEmpty()) {
                chars += reasoningText.length();
                phase = Phase.REASONING;
                remember(reasoningText);
            }
            String content = delta.content().orElse(null);
            if (content != null && !content.isEmpty()) {
                text.append(content);
                textDelta.append(content);
                chars += content.length();
                phase = Phase.TEXT;
                remember(content);
            }
            delta.toolCalls().ifPresent(calls -> calls.forEach(this::addToolCall));
            choice.finishReason().ifPresent(f -> finishReason = f.asString());
        }
        return textDelta.toString();
    }

    private void addToolCall(ChatCompletionChunk.Choice.Delta.ToolCall delta) {
        String id = delta.id().filter(s -> !s.isBlank()).orElse(null);
        Long index = delta._index().asKnown().orElse(null);
        ToolCallParts parts;
        if (index != null) {
            parts = toolCalls.computeIfAbsent(index, k -> new ToolCallParts());
        } else if (lastToolCall == null || (id != null && lastToolCall.id != null && !id.equals(lastToolCall.id))) {
            // index가 없으면 새 id가 올 때 새 호출로 본다
            parts = new ToolCallParts();
            toolCalls.put((long) toolCalls.size() + 1_000_000L, parts);
        } else {
            parts = lastToolCall;
        }
        lastToolCall = parts;
        if (id != null && parts.id == null) {
            parts.id = id;
        }
        delta.function().ifPresent(f -> {
            f.name().filter(s -> !s.isBlank()).ifPresent(n -> parts.name = parts.name == null ? n : parts.name);
            f.arguments().ifPresent(a -> {
                parts.arguments.append(a);
                chars += a.length();
                remember(a);
            });
        });
        phase = Phase.TOOL_CALL;
        toolName = parts.name;
    }

    /** 지금까지의 진행 상황. */
    ModelProgress progress() {
        return new ModelProgress(phase, phase == Phase.TOOL_CALL ? toolName : null, chars, tail());
    }

    /** 끝부분만 보관한다 (단계가 바뀌어도 이어 붙임: 생각에서 답으로 넘어가는 것도 보이게). */
    private void remember(String delta) {
        recent.append(delta);
        int limit = ModelProgress.TAIL_CHARS * 4;
        if (recent.length() > limit) {
            recent.delete(0, recent.length() - limit);
        }
    }

    /** 공백을 한 칸으로 줄인 끝 TAIL_CHARS자. 받은 것이 없으면 null. */
    String tail() {
        String flat = recent.toString().replaceAll("\\s+", " ").strip();
        if (flat.isEmpty()) {
            return null;
        }
        return flat.length() <= ModelProgress.TAIL_CHARS ? flat
                : flat.substring(flat.length() - ModelProgress.TAIL_CHARS);
    }

    boolean received() {
        return received;
    }

    long chars() {
        return chars;
    }

    Phase phase() {
        return phase;
    }

    String toolName() {
        return toolName;
    }

    /** finish_reason (없으면 null: 응답이 끝나기 전에 스트림이 닫힘). */
    String finishReason() {
        return finishReason;
    }

    Long promptTokens() {
        return promptTokens;
    }

    Long outputTokens() {
        return outputTokens;
    }

    /** 모은 응답. 비스트리밍 어댑터와 같은 규칙: 도구 호출 문법 제거, 도구 호출이 있으면 공백 답변은 null. */
    ModelReply reply() {
        List<ToolCallRequest> calls = new ArrayList<>();
        for (ToolCallParts p : toolCalls.values()) {
            calls.add(new ToolCallRequest(p.id, p.name, p.arguments.toString()));
        }
        String raw = text.toString();
        String result = ToolCallMarkup.strip(raw);
        boolean dropped = !raw.equals(result);
        if (!calls.isEmpty() && result != null && result.isBlank()) {
            result = null;
        }
        return new ModelReply(result, calls, dropped);
    }
}
