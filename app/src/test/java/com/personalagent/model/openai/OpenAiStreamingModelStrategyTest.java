package com.personalagent.model.openai;

import static com.personalagent.model.openai.FakeLlamaServer.finish;
import static com.personalagent.model.openai.FakeLlamaServer.pause;
import static com.personalagent.model.openai.FakeLlamaServer.reasoning;
import static com.personalagent.model.openai.FakeLlamaServer.sseError;
import static com.personalagent.model.openai.FakeLlamaServer.text;
import static com.personalagent.model.openai.FakeLlamaServer.toolArgs;
import static com.personalagent.model.openai.FakeLlamaServer.toolStart;
import static com.personalagent.model.openai.FakeLlamaServer.usage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.config.AgentProperties.ModelCall;
import com.personalagent.config.AgentProperties.ModelConfig;
import com.personalagent.model.ModelCallListener;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress.Phase;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.model.exception.ContextExceededException;
import com.personalagent.model.exception.ModelOutputLimitException;
import com.personalagent.model.exception.ModelTimeoutException;
import com.personalagent.model.exception.ModelUnavailableException;
import com.personalagent.model.springai.SpringAiOpenAiModelStrategy;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 스트리밍 어댑터 (설계서 model-streaming-design.md 7.1, R1~R12). idle-timeout은 300ms. */
class OpenAiStreamingModelStrategyTest {

    static final Duration IDLE = Duration.ofMillis(300);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final List<ToolDefinition> TOOLS = List.of(new ToolDefinition("file_write", "파일 쓰기",
            "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"},\"content\":{\"type\":\"string\"}},"
                    + "\"required\":[\"path\",\"content\"]}"));

    FakeLlamaServer server;
    OpenAiStreamingModelStrategy strategy;
    final Recorder rec = new Recorder();

    /** 진행 알림과 답변 조각 기록. */
    static class Recorder implements ModelCallListener {
        final List<ModelProgress> progress = Collections.synchronizedList(new ArrayList<>());
        final StringBuilder text = new StringBuilder();

        @Override
        public void onProgress(ModelProgress p) {
            progress.add(p);
        }

        @Override
        public synchronized void onText(String delta) {
            text.append(delta);
        }

        List<Phase> phases() {
            List<Phase> result = new ArrayList<>();
            for (ModelProgress p : List.copyOf(progress)) {
                if (result.isEmpty() || result.getLast() != p.phase()) {
                    result.add(p.phase());
                }
            }
            return result;
        }
    }

    static ModelConfig config(String baseUrl) {
        return new ModelConfig("local", baseUrl, "m", 1.0, 0.95, 64, 32768, true, 1024);
    }

    static OpenAiStreamingModelStrategy strategy(String baseUrl) {
        return new OpenAiStreamingModelStrategy(config(baseUrl),
                new ModelCall(0, Duration.ofMillis(1), Duration.ofSeconds(5), IDLE, 1));
    }

    @BeforeEach
    void setUp() throws IOException {
        server = new FakeLlamaServer();
        strategy = strategy(server.baseUrl());
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    ModelReply call() {
        return strategy.call("sys", List.of(AgentMessage.user("안녕")), TOOLS, rec);
    }

    @Test
    void R1_답변만_조각과_진행을_알리고_텍스트_응답() {
        server.sse(text("안녕"), text("하세요"), finish("stop"), usage(10, 2));

        ModelReply reply = call();

        assertThat(reply.text()).isEqualTo("안녕하세요");
        assertThat(reply.hasToolCalls()).isFalse();
        assertThat(rec.text.toString()).isEqualTo("안녕하세요");
        assertThat(rec.phases()).containsExactly(Phase.PROMPT, Phase.TEXT, Phase.DONE);
        assertThat(rec.progress.getLast().chars()).isEqualTo(5);
    }

    @Test
    void R2_도구_인자가_여러_조각이면_합쳐서_한_건() {
        server.sse(toolStart(0, "call_1", "file_write"), toolArgs(0, "{\"path\":\"a.txt\","),
                toolArgs(0, "\"content\":\"hi\"}"), finish("tool_calls"));

        ModelReply reply = call();

        assertThat(reply.text()).isNull();
        assertThat(reply.toolCalls()).containsExactly(
                new ToolCallRequest("call_1", "file_write", "{\"path\":\"a.txt\",\"content\":\"hi\"}"));
        assertThat(rec.progress).anySatisfy(p -> {
            assertThat(p.phase()).isEqualTo(Phase.TOOL_CALL);
            assertThat(p.toolName()).isEqualTo("file_write");
        });
    }

    @Test
    void R3_도구_두_건은_index별로_순서대로() {
        server.sse(toolStart(0, "a", "file_write"), toolArgs(0, "{\"path\":\"1\"}"),
                toolStart(1, "b", "file_write"), toolArgs(1, "{\"path\":"), toolArgs(1, "\"2\"}"),
                finish("tool_calls"));

        ModelReply reply = call();

        assertThat(reply.toolCalls()).extracting(ToolCallRequest::id, ToolCallRequest::argumentsJson)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("a", "{\"path\":\"1\"}"),
                        org.assertj.core.groups.Tuple.tuple("b", "{\"path\":\"2\"}"));
    }

    @Test
    void R4_생각은_답변에_넣지_않고_REASONING으로_알림() {
        server.sse(reasoning("음..."), reasoning("그러니까"), text("답"), finish("stop"));

        ModelReply reply = call();

        assertThat(reply.text()).isEqualTo("답");
        assertThat(rec.text.toString()).isEqualTo("답");
        assertThat(rec.phases()).containsExactly(Phase.PROMPT, Phase.REASONING, Phase.TEXT, Phase.DONE);
    }

    @Test
    void 진행에는_생각과_답의_끝부분이_공백을_줄여_실림() {
        String longThought = "명령 1의 출력:\n" + "line\n".repeat(100);
        server.sse(reasoning(longThought), reasoning("  그러니까\n"), text("답"), finish("stop"));

        call();

        List<String> tails = rec.progress.stream().map(ModelProgress::tail).filter(java.util.Objects::nonNull).toList();
        assertThat(tails.getFirst()).hasSize(ModelProgress.TAIL_CHARS).endsWith("line line").doesNotContain("\n");
        assertThat(tails.getLast()).endsWith("line 그러니까 답");
    }

    @Test
    void R5_답변에_섞인_도구_호출_문법은_제거() {
        server.sse(text("확인할게요 <|tool_call>call:file_read{path:\"a\"}"), text("<tool_call|>"), finish("stop"));

        ModelReply reply = call();
        assertThat(reply.text()).isEqualTo("확인할게요");
        // 지운 도구 호출은 실행되지 않으므로 루프가 다시 묻게 알린다
        assertThat(reply.droppedToolMarkup()).isTrue();
    }

    @Test
    void R6_finish_length면_ModelOutputLimitException() {
        server.sse(text("아주 긴 답"), finish("length"));

        assertThatThrownBy(this::call).isInstanceOf(ModelOutputLimitException.class)
                .extracting(e -> ((ModelOutputLimitException) e).maxOutputTokens()).isEqualTo(1024);
    }

    @Test
    void R7_첫_청크_전에_멈추면_ModelTimeoutException() {
        server.sse(pause(2000), text("늦은 답"), finish("stop"));

        long start = System.nanoTime();
        assertThatThrownBy(this::call).isInstanceOf(ModelTimeoutException.class).hasMessageContaining("첫 응답 전");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1500));
    }

    @Test
    void R8_생성_도중_멈추면_단계와_받은_글자_수를_알림() {
        server.sse(toolStart(0, "c", "file_write"), toolArgs(0, "{\"content\":\"12345"), pause(2000), finish("stop"));

        assertThatThrownBy(this::call).isInstanceOf(ModelTimeoutException.class)
                .hasMessageContaining("file_write 인자 작성 중").hasMessageContaining("17자");
    }

    @Test
    void R9_청크가_계속_오면_idle의_10배가_넘게_걸려도_성공() {
        List<FakeLlamaServer.Step> steps = new ArrayList<>();
        for (int i = 0; i < 35; i++) {
            steps.add(text("가"));
            steps.add(pause(100));
        }
        steps.add(finish("stop"));
        server.sse(steps.toArray(FakeLlamaServer.Step[]::new));

        long start = System.nanoTime();
        ModelReply reply = call();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThan(IDLE.multipliedBy(10));
        assertThat(reply.text()).hasSize(35);
    }

    @Test
    void R10_연결_거부는_ModelUnavailableException() throws IOException {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        OpenAiStreamingModelStrategy closed = strategy("http://127.0.0.1:" + port);

        assertThatThrownBy(() -> closed.call("sys", List.of(AgentMessage.user("x")), List.of(), rec))
                .isInstanceOf(ModelUnavailableException.class)
                .isNotInstanceOf(ModelTimeoutException.class);
    }

    @Test
    void R10_HTTP_500은_ModelUnavailableException() {
        server.error(500, "{\"error\":{\"code\":500,\"message\":\"boom\",\"type\":\"server_error\"}}");

        assertThatThrownBy(this::call).isInstanceOf(ModelUnavailableException.class);
    }

    @Test
    void R10_컨텍스트_초과_400은_ContextExceededException() {
        server.error(400, "{\"error\":{\"code\":400,\"message\":\"the request exceeds the available context size\","
                + "\"type\":\"exceed_context_size_error\"}}");

        assertThatThrownBy(this::call).isInstanceOf(ContextExceededException.class);
    }

    @Test
    void R10_스트림_중_오류_이벤트는_ModelUnavailableException_컨텍스트_초과면_ContextExceeded() {
        server.sse(text("시작"), sseError("server_error", "parse failed"));
        assertThatThrownBy(this::call).isInstanceOf(ModelUnavailableException.class);

        server.sse(sseError("exceed_context_size_error", "exceeds the available context size"));
        assertThatThrownBy(this::call).isInstanceOf(ContextExceededException.class);
    }

    @Test
    void R10_finish_reason_없이_끝나면_ModelUnavailableException() {
        server.sse(text("중간까지"));

        assertThatThrownBy(this::call).isInstanceOf(ModelUnavailableException.class)
                .hasMessageContaining("끝나기 전에");
    }

    @Test
    void R11_스트리밍_중_인터럽트되면_바로_REQUEST_TIMEOUT이고_서버도_연결_종료를_감지() throws Exception {
        List<FakeLlamaServer.Step> steps = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            steps.add(text("가"));
            steps.add(pause(50));
        }
        server.sse(steps.toArray(FakeLlamaServer.Step[]::new));
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        Thread caller = Thread.ofVirtual().start(() -> {
            try {
                call();
                failure.complete(null);
            } catch (Throwable t) {
                failure.complete(t);
            }
        });
        TimeUnit.MILLISECONDS.sleep(400);

        long start = System.nanoTime();
        caller.interrupt();
        Throwable t = failure.get(2, TimeUnit.SECONDS);

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
        assertThat(t).isInstanceOf(AgentException.class);
        assertThat(((AgentException) t).code()).isEqualTo(ErrorCode.REQUEST_TIMEOUT);
        server.clientClosed.get(3, TimeUnit.SECONDS);
    }

    @Test
    void R12_요청_본문은_stream_필드를_빼면_비스트리밍_어댑터와_같음() {
        List<AgentMessage> history = List.of(
                AgentMessage.user("파일 만들어"),
                AgentMessage.assistant(null, List.of(new ToolCallRequest("call_1", "file_write", "{bad"))),
                AgentMessage.tool("call_1", "file_write", "ok"),
                AgentMessage.assistant("만들었어요", List.of()),
                AgentMessage.user("고마워"));
        server.sse(text("네"), finish("stop"));
        strategy.call("sys", history, TOOLS, rec);
        server.plain("{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":\"네\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}");
        new SpringAiOpenAiModelStrategy(config(server.baseUrl()), Duration.ofSeconds(5)).call("sys", history, TOOLS);

        ObjectNode streaming = (ObjectNode) JSON.readTree(server.requests().get(0));
        ObjectNode plain = (ObjectNode) JSON.readTree(server.requests().get(1));
        assertThat(streaming.get("stream").asBoolean()).isTrue();
        assertThat(streaming.at("/stream_options/include_usage").asBoolean()).isTrue();
        assertThat(streaming.get("max_tokens").asInt()).isEqualTo(1024);
        streaming.remove(List.of("stream", "stream_options"));
        plain.remove(List.of("stream", "stream_options"));
        JsonNode expected = plain;
        assertThat(streaming).isEqualTo(expected);
    }

    @Test
    void 도구와_함께_생각_없이_부르면_enable_thinking_false와_도구와_설정의_출력_한도를_보내고_두_어댑터가_같음() {
        List<AgentMessage> history = List.of(AgentMessage.user("main.js 7번째 줄 다음에 한 줄 넣어"));
        server.sse(text("넣었습니다"), finish("stop"));
        assertThat(strategy.callWithoutThinking("sys", history, TOOLS, rec).text()).isEqualTo("넣었습니다");
        server.plain("{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":\"네\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}");
        new SpringAiOpenAiModelStrategy(config(server.baseUrl()), Duration.ofSeconds(5))
                .callWithoutThinking("sys", history, TOOLS, ModelCallListener.NONE);

        ObjectNode streaming = (ObjectNode) JSON.readTree(server.requests().get(0));
        ObjectNode plain = (ObjectNode) JSON.readTree(server.requests().get(1));
        assertThat(streaming.at("/chat_template_kwargs/enable_thinking").isBoolean()).isTrue();
        assertThat(streaming.at("/chat_template_kwargs/enable_thinking").asBoolean()).isFalse();
        assertThat(streaming.get("max_tokens").asInt()).isEqualTo(1024);
        assertThat(streaming.get("tools").size()).isEqualTo(TOOLS.size());
        streaming.remove(List.of("stream", "stream_options"));
        plain.remove(List.of("stream", "stream_options"));
        JsonNode expected = plain;
        assertThat(streaming).isEqualTo(expected);

        // 보통 호출은 그대로 (생각 켜짐, 설정의 출력 한도)
        server.sse(text("네"), finish("stop"));
        call();
        ObjectNode normal = (ObjectNode) JSON.readTree(server.requests().get(2));
        assertThat(normal.has("chat_template_kwargs")).isFalse();
        assertThat(normal.get("max_tokens").asInt()).isEqualTo(1024);
    }
}
