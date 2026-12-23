package com.personalagent.model.springai;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import com.personalagent.config.AgentProperties.ModelConfig;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.exception.ModelUnavailableException;
import com.personalagent.model.openai.OpenAiCompat;

/** 21.1 M3 및 응답 변환. */
class SpringAiOpenAiModelStrategyTest {

    @Test
    void M3_내부_메시지를_Spring_AI_메시지로_변환하고_연속_TOOL은_묶음() {
        List<AgentMessage> history = List.of(
                AgentMessage.user("안녕"),
                AgentMessage.assistant(null, List.of(
                        new ToolCallRequest("c1", "file_list", "{}"),
                        new ToolCallRequest("c2", "file_read", "{\"path\":\"a.txt\"}"))),
                AgentMessage.tool("c1", "file_list", "[]"),
                AgentMessage.tool("c2", "file_read", "hello"),
                AgentMessage.assistant("완료", List.of()),
                AgentMessage.user("다음"),
                AgentMessage.assistant(null, List.of(new ToolCallRequest("c3", "file_list", "{}"))),
                AgentMessage.tool("c3", "file_list", "[]"));

        List<Message> messages = SpringAiOpenAiModelStrategy.toSpringMessages("sys", history);

        assertThat(messages).hasSize(8);
        assertThat(messages.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(messages.get(0).getText()).isEqualTo("sys");
        assertThat(messages.get(1)).isInstanceOf(UserMessage.class);
        assertThat(messages.get(1).getText()).isEqualTo("안녕");

        AssistantMessage a1 = (AssistantMessage) messages.get(2);
        assertThat(a1.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly("c1", "c2");
        assertThat(a1.getToolCalls().get(1).arguments()).isEqualTo("{\"path\":\"a.txt\"}");
        assertThat(a1.getToolCalls().get(1).name()).isEqualTo("file_read");

        ToolResponseMessage t1 = (ToolResponseMessage) messages.get(3);
        assertThat(t1.getResponses()).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("c1", "c2");
        assertThat(t1.getResponses().get(1).name()).isEqualTo("file_read");
        assertThat(t1.getResponses().get(1).responseData()).isEqualTo("hello");

        assertThat(messages.get(4)).isInstanceOf(AssistantMessage.class);
        assertThat(messages.get(4).getText()).isEqualTo("완료");
        assertThat(messages.get(5)).isInstanceOf(UserMessage.class);
        assertThat(messages.get(6)).isInstanceOf(AssistantMessage.class);
        assertThat(((ToolResponseMessage) messages.get(7)).getResponses()).hasSize(1);
    }

    @Test
    void 잘못된_arguments는_요청시에만_빈_객체로_대체() {
        assertThat(OpenAiCompat.sanitizeArguments("{bad")).isEqualTo("{}");
        assertThat(OpenAiCompat.sanitizeArguments("[1]")).isEqualTo("{}");
        assertThat(OpenAiCompat.sanitizeArguments(null)).isEqualTo("{}");
        assertThat(OpenAiCompat.sanitizeArguments("{\"a\":1}")).isEqualTo("{\"a\":1}");
    }

    @Test
    void 비스트리밍도_finish_length면_잘린_응답으로_판단() {
        AssistantMessage out = AssistantMessage.builder().content("잘린 답").build();
        var length = org.springframework.ai.chat.metadata.ChatGenerationMetadata.builder().finishReason("LENGTH").build();
        var stop = org.springframework.ai.chat.metadata.ChatGenerationMetadata.builder().finishReason("STOP").build();

        assertThat(SpringAiOpenAiModelStrategy.isTruncated(new ChatResponse(List.of(new Generation(out, length)))))
                .isTrue();
        assertThat(SpringAiOpenAiModelStrategy.isTruncated(new ChatResponse(List.of(new Generation(out, stop)))))
                .isFalse();
        assertThat(SpringAiOpenAiModelStrategy.isTruncated(new ChatResponse(List.of(new Generation(out))))).isFalse();
    }

    @Test
    void 응답에서_텍스트와_도구호출_추출() {
        AssistantMessage out = AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("id1", "function", "file_list", "{\"path\":\".\"}")))
                .build();
        ModelReply reply = SpringAiOpenAiModelStrategy.toModelReply(new ChatResponse(List.of(new Generation(out))));

        assertThat(reply.hasToolCalls()).isTrue();
        assertThat(reply.text()).isNull();
        assertThat(reply.toolCalls()).containsExactly(new ToolCallRequest("id1", "file_list", "{\"path\":\".\"}"));

        ModelReply text = SpringAiOpenAiModelStrategy.toModelReply(
                new ChatResponse(List.of(new Generation(new AssistantMessage("안녕하세요")))));
        assertThat(text.hasToolCalls()).isFalse();
        assertThat(text.text()).isEqualTo("안녕하세요");
        assertThat(text.droppedToolMarkup()).isFalse();
    }

    @Test
    void 해석하지_못한_도구_호출_문법은_지우고_지웠다고_알린다() {
        AssistantMessage out = AssistantMessage.builder()
                .content("수정하겠습니다.\n<|tool_call>call:file_edit{path:<|\"|>calc.py<|\"|>}<tool_call|>")
                .build();
        ModelReply reply = SpringAiOpenAiModelStrategy.toModelReply(new ChatResponse(List.of(new Generation(out))));

        assertThat(reply.text()).isEqualTo("수정하겠습니다.");
        assertThat(reply.hasToolCalls()).isFalse();
        assertThat(reply.droppedToolMarkup()).isTrue();
    }

    @Test
    void 샘플링_설정을_요청_옵션에_반영하고_top_k는_본문_추가_필드로_전달() {
        var strategy = new SpringAiOpenAiModelStrategy(
                new ModelConfig("local", "http://llama:8080", "gemma-4-26b-a4b", 1.0, 0.95, 64, null),
                Duration.ofSeconds(120));

        assertThat(strategy.baseOptions().getTemperature()).isEqualTo(1.0);
        assertThat(strategy.baseOptions().getTopP()).isEqualTo(0.95);
        assertThat(strategy.baseOptions().getExtraBody()).containsEntry("top_k", 64);
    }

    @Test
    void top_k가_없으면_추가_필드를_보내지_않음() {
        var strategy = new SpringAiOpenAiModelStrategy(
                new ModelConfig("local", "http://llama:8080", "m", null, null, null, null), Duration.ofSeconds(120));

        assertThat(strategy.baseOptions().getExtraBody()).isNullOrEmpty();
    }

    @Test
    void base_url에_v1_경로를_붙임() {
        assertThat(OpenAiCompat.apiBaseUrl("http://llama:8080")).isEqualTo("http://llama:8080/v1");
        assertThat(OpenAiCompat.apiBaseUrl("http://llama:8080/")).isEqualTo("http://llama:8080/v1");
        assertThat(OpenAiCompat.apiBaseUrl("http://llama:8080/v1")).isEqualTo("http://llama:8080/v1");
    }

    @Test
    void llama_컨텍스트_초과_400은_ContextExceededException으로_변환() {
        var exceeded = com.openai.errors.BadRequestException.builder()
                .headers(com.openai.core.http.Headers.builder().build())
                .error(com.openai.models.ErrorObject.builder()
                        .message("request (40000 tokens) exceeds the available context size (32768 tokens), try increasing it")
                        .type("exceed_context_size_error").code((String) null).param((String) null).build())
                .build();
        assertThat(OpenAiCompat.translate(new RuntimeException(exceeded), () -> "timeout"))
                .isInstanceOf(com.personalagent.model.exception.ContextExceededException.class);

        var otherBadRequest = com.openai.errors.BadRequestException.builder()
                .headers(com.openai.core.http.Headers.builder().build())
                .error(com.openai.models.ErrorObject.builder()
                        .message("invalid tool schema").type("invalid_request_error").code((String) null).param((String) null).build())
                .build();
        assertThat(OpenAiCompat.translate(new RuntimeException(otherBadRequest), () -> "timeout"))
                .isInstanceOf(com.personalagent.common.exception.AgentException.class);
    }

    @Test
    void 연결_실패는_ModelUnavailableException으로_변환() {
        RuntimeException e = new RuntimeException(new java.net.ConnectException("refused"));
        assertThat(OpenAiCompat.translate(e, () -> "timeout")).isInstanceOf(ModelUnavailableException.class);
    }

    @Test
    void 타임아웃은_ModelTimeoutException으로_변환() {
        RuntimeException e = new RuntimeException(new java.net.SocketTimeoutException("timeout"));
        assertThat(OpenAiCompat.translate(e, () -> "timeout")).isInstanceOf(com.personalagent.model.exception.ModelTimeoutException.class);
    }
}
