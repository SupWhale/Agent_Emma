package com.personalagent.model.springai;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;

import com.personalagent.config.AgentProperties.ModelConfig;
import com.personalagent.model.ModelCallListener;
import com.personalagent.model.ModelStrategy;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.model.exception.ModelOutputLimitException;
import com.personalagent.model.openai.OpenAiCompat;
import com.personalagent.model.support.ToolCallMarkup;

/**
 * Spring AI 2.0 OpenAI ChatModel 어댑터. Spring AI 타입은 이 패키지 밖으로 노출하지 않는다.
 * Spring AI 2.0의 {@code ChatModel.call}은 도구를 실행하지 않으므로, 도구 정의만 전달하고 실행은 AgentLoop가 담당한다.
 */
public class SpringAiOpenAiModelStrategy implements ModelStrategy {

    private final String name;
    private final ChatModel chatModel;
    private final OpenAiChatOptions baseOptions;
    private final Duration readTimeout;

    /** 설정으로 OpenAI 호환 ChatModel을 생성한다. 재시도는 ModelRouter가 담당하므로 SDK 재시도는 끈다. */
    public SpringAiOpenAiModelStrategy(ModelConfig config, Duration readTimeout) {
        this.name = config.name();
        this.readTimeout = readTimeout;
        this.baseOptions = OpenAiChatOptions.builder()
                .baseUrl(OpenAiCompat.apiBaseUrl(config.baseUrl()))
                .apiKey("")                       // 빈 문자열이면 인증 없는 모드 (llama-server)
                .model(config.model())
                .temperature(config.temperature())
                .topP(config.topP())
                // OpenAI API에는 top_k가 없어 Spring AI가 무시하므로, 요청 본문에 직접 넣는다 (llama-server 지원)
                .extraBody(config.topK() == null ? null : Map.of("top_k", config.topK()))
                .maxTokens(config.maxOutputTokens())
                .timeout(readTimeout)
                .maxRetries(0)
                .build();
        this.chatModel = OpenAiChatModel.builder().options(baseOptions).build();
    }

    /** 테스트용: ChatModel을 직접 지정한다. */
    SpringAiOpenAiModelStrategy(String name, ChatModel chatModel, OpenAiChatOptions baseOptions) {
        this.name = name;
        this.chatModel = chatModel;
        this.baseOptions = baseOptions;
        this.readTimeout = Duration.ZERO;
    }

    /** 기본 요청 옵션 (테스트용). */
    OpenAiChatOptions baseOptions() {
        return baseOptions;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public ModelReply call(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools) {
        return call(systemPrompt, history, baseOptions.mutate()
                .toolCallbacks(tools.stream().<ToolCallback>map(DefinitionOnlyToolCallback::of).toList())
                .build());
    }

    @Override
    public ModelReply callWithoutThinking(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools,
                                          ModelCallListener listener) {
        return call(systemPrompt, history, baseOptions.mutate()
                .toolCallbacks(tools.stream().<ToolCallback>map(DefinitionOnlyToolCallback::of).toList())
                .extraBody(noThinking())
                .build());
    }

    /** 기본 extraBody에 chat_template_kwargs.enable_thinking=false를 더한 것. */
    private Map<String, Object> noThinking() {
        Map<String, Object> extraBody = new HashMap<>(
                baseOptions.getExtraBody() == null ? Map.of() : baseOptions.getExtraBody());
        extraBody.put("chat_template_kwargs", Map.of("enable_thinking", false));
        return extraBody;
    }

    private ModelReply call(String systemPrompt, List<AgentMessage> history, OpenAiChatOptions options) {
        Prompt prompt = new Prompt(toSpringMessages(systemPrompt, history), options);
        ChatResponse response;
        try {
            response = chatModel.call(prompt);
        } catch (RuntimeException e) {
            throw OpenAiCompat.translate(e, () -> "모델 응답이 " + readTimeout.toSeconds()
                    + "초 안에 끝나지 않아 중단했습니다. 응답이 너무 길면 작업을 나눠 요청하세요");
        }
        if (isTruncated(response)) {
            throw new ModelOutputLimitException(options.getMaxTokens());
        }
        return toModelReply(response);
    }


    /** 내부 메시지 → Spring AI 메시지. 연속된 TOOL 메시지는 하나의 ToolResponseMessage로 묶는다. */
    static List<Message> toSpringMessages(String systemPrompt, List<AgentMessage> history) {
        List<Message> result = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            result.add(new SystemMessage(systemPrompt));
        }
        List<ToolResponseMessage.ToolResponse> pendingTools = new ArrayList<>();
        for (AgentMessage m : history) {
            if (m.role() != com.personalagent.model.dto.Role.TOOL && !pendingTools.isEmpty()) {
                result.add(ToolResponseMessage.builder().responses(List.copyOf(pendingTools)).build());
                pendingTools.clear();
            }
            switch (m.role()) {
                case USER -> result.add(new UserMessage(m.text() == null ? "" : m.text()));
                case ASSISTANT -> result.add(AssistantMessage.builder()
                        .content(m.text())
                        .toolCalls(m.toolCalls().stream()
                                .map(c -> new AssistantMessage.ToolCall(c.id(), "function", c.name(),
                                        OpenAiCompat.sanitizeArguments(c.argumentsJson())))
                                .toList())
                        .build());
                case TOOL -> pendingTools.add(new ToolResponseMessage.ToolResponse(
                        m.toolCallId(), m.toolName(), m.result() == null ? "" : m.result()));
            }
        }
        if (!pendingTools.isEmpty()) {
            result.add(ToolResponseMessage.builder().responses(List.copyOf(pendingTools)).build());
        }
        return result;
    }


    /** Spring AI 응답 → ModelReply. */
    static ModelReply toModelReply(ChatResponse response) {
        Generation generation = response == null ? null : response.getResult();
        if (generation == null || generation.getOutput() == null) {
            return ModelReply.text("");
        }
        AssistantMessage output = generation.getOutput();
        List<ToolCallRequest> calls = output.getToolCalls().stream()
                .map(tc -> new ToolCallRequest(tc.id(), tc.name(), tc.arguments()))
                .toList();
        String raw = output.getText();
        String text = ToolCallMarkup.strip(raw);
        boolean dropped = !Objects.equals(raw, text);
        if (!calls.isEmpty() && text != null && text.isBlank()) {
            text = null;
        }
        return new ModelReply(text, calls, dropped);
    }

    /** 출력 한도에 걸려 잘린 응답인지 (finish_reason=length). */
    static boolean isTruncated(ChatResponse response) {
        Generation generation = response == null ? null : response.getResult();
        return generation != null && generation.getMetadata() != null
                && "length".equalsIgnoreCase(generation.getMetadata().getFinishReason());
    }


    /** 이름·설명·스키마만 가진 도구 정의. Spring AI가 실행을 시도하면 예외를 던진다. */
    record DefinitionOnlyToolCallback(org.springframework.ai.tool.definition.ToolDefinition definition)
            implements ToolCallback {

        static DefinitionOnlyToolCallback of(ToolDefinition d) {
            return new DefinitionOnlyToolCallback(DefaultToolDefinition.builder()
                    .name(d.name())
                    .description(d.description())
                    .inputSchema(d.inputSchemaJson())
                    .build());
        }

        @Override
        public org.springframework.ai.tool.definition.ToolDefinition getToolDefinition() {
            return definition;
        }

        @Override
        public String call(String toolInput) {
            throw new UnsupportedOperationException("도구 실행은 AgentLoop가 담당합니다: " + definition.name());
        }
    }
}
