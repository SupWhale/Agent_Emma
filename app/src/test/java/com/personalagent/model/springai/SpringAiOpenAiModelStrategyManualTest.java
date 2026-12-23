package com.personalagent.model.springai;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.personalagent.config.AgentProperties.ModelConfig;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.ToolDefinition;

/**
 * 실제 OpenAI 호환 모델 서버에 대한 수동 확인용 테스트.
 * 예: MANUAL_MODEL_BASE_URL=http://localhost:8080 MANUAL_MODEL_NAME=gemma-4-26b-a4b ./gradlew test --tests '*ManualTest'
 */
@EnabledIfEnvironmentVariable(named = "MANUAL_MODEL_BASE_URL", matches = ".+")
class SpringAiOpenAiModelStrategyManualTest {

    private final SpringAiOpenAiModelStrategy strategy = new SpringAiOpenAiModelStrategy(
            new ModelConfig("local", System.getenv("MANUAL_MODEL_BASE_URL"), System.getenv("MANUAL_MODEL_NAME"), 0.2, null, null, null),
            Duration.ofSeconds(120));

    private static final ToolDefinition FILE_LIST = new ToolDefinition("file_list",
            "작업 공간의 디렉터리 항목을 나열합니다",
            "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\",\"description\":\"상대 경로\"}}}");

    @Test
    void 텍스트_응답() {
        ModelReply reply = strategy.call("간결하게 답하세요.", List.of(AgentMessage.user("1+1은? 숫자만 답하세요.")), List.of());
        System.out.println("text reply: " + reply);
        assertThat(reply.hasToolCalls()).isFalse();
        assertThat(reply.text()).contains("2");
    }

    @Test
    void 도구_호출_후_결과_전달() {
        List<AgentMessage> history = new ArrayList<>(List.of(
                AgentMessage.user("작업 공간 루트(.)의 파일 목록을 file_list 도구로 확인해서 알려줘")));
        ModelReply first = strategy.call("필요하면 도구를 사용하세요.", history, List.of(FILE_LIST));
        System.out.println("first reply: " + first);
        assertThat(first.hasToolCalls()).isTrue();
        assertThat(first.toolCalls().getFirst().name()).isEqualTo("file_list");

        history.add(AgentMessage.assistant(first.text(), first.toolCalls()));
        first.toolCalls().forEach(c -> history.add(AgentMessage.tool(c.id(), c.name(),
                "[{\"name\":\"notes.txt\",\"type\":\"file\",\"size\":12}]")));
        ModelReply second = strategy.call("필요하면 도구를 사용하세요.", history, List.of(FILE_LIST));
        System.out.println("second reply: " + second);
        assertThat(second.hasToolCalls()).isFalse();
        assertThat(second.text()).contains("notes.txt");
    }
}
