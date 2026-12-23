package com.personalagent.model.openai;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.openai.core.JsonValue;
import com.openai.core.Timeout;
import com.openai.core.http.HttpClient;
import com.openai.core.http.StreamResponse;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageParam;
import com.openai.models.chat.completions.ChatCompletionMessageToolCall;
import com.openai.models.chat.completions.ChatCompletionStreamOptions;
import com.openai.models.chat.completions.ChatCompletionSystemMessageParam;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import com.openai.models.chat.completions.ChatCompletionUserMessageParam;
import com.personalagent.config.AgentProperties.ModelCall;
import com.personalagent.config.AgentProperties.ModelConfig;
import com.personalagent.model.ModelCallListener;
import com.personalagent.model.ModelStrategy;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.model.exception.ModelOutputLimitException;
import com.personalagent.model.exception.ModelUnavailableException;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * OpenAI 호환 스트리밍 어댑터 (설계서 model-streaming-design.md 4.3). openai-java의 동기 스트리밍을 호출 스레드에서 직접 읽는다.
 * 청크 사이 간격만 제한하고(idle-timeout) 전체 시간은 제한하지 않으며, 길이는 max_tokens로 제한한다.
 * openai-java 타입은 이 패키지 밖으로 노출하지 않는다.
 */
public class OpenAiStreamingModelStrategy implements ModelStrategy {

    private static final Logger log = LoggerFactory.getLogger(OpenAiStreamingModelStrategy.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };

    private final ModelConfig config;
    private final Duration idleTimeout;
    private final OpenAIClient client;

    public OpenAiStreamingModelStrategy(ModelConfig config, ModelCall modelCall) {
        this.config = config;
        this.idleTimeout = modelCall.idleTimeout();
        Timeout timeout = Timeout.builder()
                .connect(Duration.ofSeconds(10))
                .read(idleTimeout)               // 청크 사이 최대 간격. 첫 청크 전(프롬프트 처리)도 포함
                .write(Duration.ofSeconds(30))
                .request(Duration.ZERO)          // 전체 시간 제한 없음: max_tokens와 요청·작업 제한 시간이 상한
                .build();
        HttpClient http = SpringAiOpenAiHttpClient.builder()
                .timeout(timeout)
                // Spring AI의 인증 없는 모드와 같게: 자리표시 키를 넣고 헤더는 지운다
                .interceptor(chain -> chain.proceed(chain.request().newBuilder().removeHeader("Authorization").build()))
                .build();
        this.client = new OpenAIClientImpl(ClientOptions.builder()
                .httpClient(http)
                .baseUrl(OpenAiCompat.apiBaseUrl(config.baseUrl()))
                .apiKey("no-auth")
                .timeout(timeout)                // 요청별 기본값도 같은 Timeout이어야 read와 request가 분리된 채 유지된다
                .maxRetries(0)                   // 재시도는 ModelRouter
                .build());
    }

    @Override
    public String name() {
        return config.name();
    }

    @Override
    public ModelReply call(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools) {
        return call(systemPrompt, history, tools, ModelCallListener.NONE);
    }

    @Override
    public ModelReply call(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools,
                           ModelCallListener listener) {
        return stream(request(systemPrompt, history, tools), config.maxOutputTokens(), listener);
    }

    @Override
    public ModelReply callWithoutThinking(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools,
                                          ModelCallListener listener) {
        ChatCompletionCreateParams params = request(systemPrompt, history, tools).toBuilder()
                .putAdditionalBodyProperty("chat_template_kwargs", JsonValue.from(Map.of("enable_thinking", false)))
                .build();
        return stream(params, config.maxOutputTokens(), listener);
    }

    private ModelReply stream(ChatCompletionCreateParams params, int maxOutputTokens, ModelCallListener listener) {
        StreamAccumulator acc = new StreamAccumulator();
        long start = System.nanoTime();
        long[] firstChunk = {-1};
        String outcome = "ok";
        notify(listener, ModelProgress.of(ModelProgress.Phase.PROMPT));
        try (StreamResponse<ChatCompletionChunk> stream = client.chat().completions().createStreaming(params)) {
            stream.stream().forEach(chunk -> {
                if (firstChunk[0] < 0) {
                    firstChunk[0] = System.nanoTime();
                }
                String text = acc.add(chunk);
                if (!text.isEmpty()) {
                    notifyText(listener, text);
                }
                notify(listener, acc.progress());
            });
        } catch (RuntimeException e) {
            RuntimeException translated = OpenAiCompat.translate(e, () -> timeoutMessage(acc));
            outcome = translated.getClass().getSimpleName();
            throw translated;
        } finally {
            logCall(acc, start, firstChunk[0], outcome);
        }
        if (acc.finishReason() == null) {
            throw new ModelUnavailableException("모델 응답이 끝나기 전에 스트림이 닫혔습니다");
        }
        if ("length".equals(acc.finishReason())) {
            throw new ModelOutputLimitException(maxOutputTokens);
        }
        notify(listener, new ModelProgress(ModelProgress.Phase.DONE, null, acc.chars()));
        return acc.reply();
    }

    /**
     * 요청 본문. 비스트리밍 어댑터(Spring AI)가 보내는 내용과 같고 stream·stream_options만 다르다.
     * max_tokens는 OpenAI에서 deprecated(max_completion_tokens 권장)지만 llama-server와 Spring AI가 쓰는 필드라 그대로 쓴다.
     */
    @SuppressWarnings("deprecation")
    ChatCompletionCreateParams request(String systemPrompt, List<AgentMessage> history, List<ToolDefinition> tools) {
        ChatCompletionCreateParams.Builder b = ChatCompletionCreateParams.builder()
                .model(config.model())
                .messages(toMessages(systemPrompt, history))
                .maxTokens(config.maxOutputTokens().longValue())
                .streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
        if (config.temperature() != null) {
            b.temperature(config.temperature());
        }
        if (config.topP() != null) {
            b.topP(config.topP());
        }
        if (config.topK() != null) {
            // OpenAI API에는 top_k가 없어 본문에 직접 넣는다 (llama-server 지원)
            b.putAdditionalBodyProperty("top_k", JsonValue.from(config.topK()));
        }
        for (ToolDefinition t : tools) {
            b.addTool(ChatCompletionFunctionTool.builder().function(toFunction(t)).build());
        }
        return b.build();
    }

    /** 내부 메시지 → OpenAI 메시지. TOOL 메시지는 tool_call_id별로 하나씩 보낸다 (Spring AI와 같은 결과). */
    static List<ChatCompletionMessageParam> toMessages(String systemPrompt, List<AgentMessage> history) {
        List<ChatCompletionMessageParam> result = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            result.add(ChatCompletionMessageParam.ofSystem(
                    ChatCompletionSystemMessageParam.builder().content(systemPrompt).build()));
        }
        for (AgentMessage m : history) {
            switch (m.role()) {
                case USER -> result.add(ChatCompletionMessageParam.ofUser(
                        ChatCompletionUserMessageParam.builder().content(m.text() == null ? "" : m.text()).build()));
                case ASSISTANT -> {
                    ChatCompletionAssistantMessageParam.Builder a = ChatCompletionAssistantMessageParam.builder();
                    if (m.text() != null) {
                        a.content(m.text());
                    }
                    if (!m.toolCalls().isEmpty()) {
                        a.toolCalls(m.toolCalls().stream()
                                .map(c -> ChatCompletionMessageToolCall.ofFunction(
                                        ChatCompletionMessageFunctionToolCall.builder()
                                                .id(c.id())
                                                .function(ChatCompletionMessageFunctionToolCall.Function.builder()
                                                        .name(c.name())
                                                        .arguments(OpenAiCompat.sanitizeArguments(c.argumentsJson()))
                                                        .build())
                                                .build()))
                                .toList());
                    }
                    result.add(ChatCompletionMessageParam.ofAssistant(a.build()));
                }
                case TOOL -> result.add(ChatCompletionMessageParam.ofTool(ChatCompletionToolMessageParam.builder()
                        .toolCallId(m.toolCallId())
                        .content(m.result() == null ? "" : m.result())
                        .build()));
                default -> throw new IllegalStateException("알 수 없는 역할: " + m.role());
            }
        }
        return result;
    }

    private static FunctionDefinition toFunction(ToolDefinition t) {
        FunctionParameters.Builder parameters = FunctionParameters.builder();
        if (t.inputSchemaJson() != null && !t.inputSchemaJson().isBlank()) {
            JSON.readValue(t.inputSchemaJson(), MAP).forEach((k, v) -> parameters.putAdditionalProperty(k, JsonValue.from(v)));
        }
        return FunctionDefinition.builder()
                .name(t.name())
                .description(t.description())
                .parameters(parameters.build())
                .strict(false)   // Spring AI 기본값과 같게
                .build();
    }

    private String timeoutMessage(StreamAccumulator acc) {
        long seconds = idleTimeout.toSeconds();
        if (!acc.received()) {
            return "모델 응답이 " + seconds + "초 동안 오지 않아 중단했습니다 (첫 응답 전)";
        }
        String where = switch (acc.phase()) {
            case TOOL_CALL -> (acc.toolName() == null ? "도구" : acc.toolName()) + " 인자 작성 중";
            case REASONING -> "생각 중";
            default -> "답변 작성 중";
        };
        return "모델 응답이 " + seconds + "초 동안 멈춰 중단했습니다 (" + where + ", " + acc.chars() + "자 받음)";
    }

    private void logCall(StreamAccumulator acc, long start, long firstChunk, String outcome) {
        log.info("model call: model={} stream=true result={} first_chunk_ms={} duration_ms={} chars={} finish={} tool={}"
                        + " prompt_tokens={} output_tokens={}",
                config.name(), outcome, firstChunk < 0 ? -1 : (firstChunk - start) / 1_000_000,
                (System.nanoTime() - start) / 1_000_000, acc.chars(), acc.finishReason(), acc.toolName(),
                acc.promptTokens(), acc.outputTokens());
    }

    private static void notify(ModelCallListener listener, ModelProgress progress) {
        try {
            listener.onProgress(progress);
        } catch (RuntimeException e) {
            log.debug("progress listener failed: {}", e.toString());
        }
    }

    private static void notifyText(ModelCallListener listener, String text) {
        try {
            listener.onText(text);
        } catch (RuntimeException e) {
            log.debug("text listener failed: {}", e.toString());
        }
    }
}
