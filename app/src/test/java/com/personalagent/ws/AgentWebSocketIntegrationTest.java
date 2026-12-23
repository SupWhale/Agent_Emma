package com.personalagent.ws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.entity.ChatMessage;
import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.chat.support.MessageJsonCodec;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.redis.repository.ChatSessionRepository;

import tools.jackson.databind.JsonNode;

/** 21.4 WebSocket 통합 테스트 (W1~W5). */
class AgentWebSocketIntegrationTest extends IntegrationTestSupport {

    @LocalServerPort
    int port;
    @Autowired
    ChatMessageRepository chatMessageRepository;
    @Autowired
    MessageJsonCodec codec;
    @Autowired
    ChatSessionRepository chatSessionRepository;

    @Test
    void W1_잘못된_토큰이면_핸드셰이크_실패() {
        assertThatThrownBy(() -> TestWsClient.connect(port, "wrong-token"))
                .isInstanceOf(ExecutionException.class);
    }

    @Test
    void W2_session_start_없이_chat_send면_SESSION_NOT_STARTED() throws Exception {
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            client.send("{\"type\":\"chat.send\",\"text\":\"hi\"}");
            JsonNode error = client.await("error");
            assertThat(error.get("code").asString()).isEqualTo("SESSION_NOT_STARTED");
        }
    }

    @Test
    void W3_텍스트_응답이면_THINKING_후_chat_reply() throws Exception {
        fakeModel.reply(ModelReply.text("안녕하세요"));
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            JsonNode started = start(client);
            String sessionId = started.get("session_id").asString();
            long chatId = started.get("chat_id").asLong();
            assertThat(started.get("model").asString()).isEqualTo("local");
            assertThat(chatSessionRepository.find(sessionId)).hasValueSatisfying(s -> {
                assertThat(s.chatId()).isEqualTo(chatId);
                assertThat(s.userId()).isEqualTo("owner");
                assertThat(s.agentId()).isEqualTo("main");
            });

            client.send("{\"type\":\"chat.send\",\"text\":\"안녕\"}");
            JsonNode status = client.next();
            assertThat(status.get("type").asString()).isEqualTo("agent.status");
            assertThat(status.get("state").asString()).isEqualTo("THINKING");
            assertThat(status.get("detail").isNull()).isTrue();

            JsonNode reply = client.await("chat.reply");
            assertThat(reply.get("text").asString()).isEqualTo("안녕하세요");
            assertThat(reply.get("chat_id").asLong()).isEqualTo(chatId);
            assertThat(reply.get("tool_count").asInt()).isZero();
            assertThat(reply.get("changes")).isEmpty();
            assertThat(reply.get("tool_errors").isArray()).isTrue();
            assertThat(reply.get("tool_errors")).isEmpty();
        }
    }

    @Test
    void W4_처리_중_재전송하면_BUSY() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        fakeModel.reply(() -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ModelReply.text("늦은 답");
        });
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            start(client);
            client.send("{\"type\":\"chat.send\",\"text\":\"첫 요청\"}");
            client.await("agent.status");
            client.send("{\"type\":\"chat.send\",\"text\":\"두번째\"}");

            JsonNode error = client.await("error");
            assertThat(error.get("code").asString()).isEqualTo("BUSY");

            release.countDown();
            assertThat(client.await("chat.reply").get("text").asString()).isEqualTo("늦은 답");
        }
    }

    @Test
    void W5_위험_도구_거절하면_REJECTED_저장_후_chat_reply() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_danger", "{\"target\":\"x\"}")))
                .reply(ModelReply.text("거절되어 실행하지 않았습니다"));
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            long chatId = start(client).get("chat_id").asLong();
            client.send("{\"type\":\"chat.send\",\"text\":\"위험한 일 해줘\"}");

            JsonNode req = client.await("tool.approval_request");
            assertThat(req.get("tool_name").asString()).isEqualTo("fake_danger");
            assertThat(req.get("arguments").asString()).isEqualTo("{\"target\":\"x\"}");
            assertThat(req.get("timeout_sec").asLong()).isEqualTo(60);
            client.send("{\"type\":\"approval.response\",\"approval_id\":\"" + req.get("approval_id").asString()
                    + "\",\"approved\":false}");

            JsonNode reply = client.await("chat.reply");
            assertThat(reply.get("text").asString()).isEqualTo("거절되어 실행하지 않았습니다");
            // 모델 답변과 무관하게 실제로 거절된 도구를 알려준다
            assertThat(reply.get("tool_count").asInt()).isEqualTo(1);
            assertThat(reply.get("changes")).isEmpty();
            assertThat(reply.get("tool_errors")).hasSize(1);
            assertThat(reply.get("tool_errors").get(0).get("name").asString()).isEqualTo("fake_danger");
            assertThat(reply.get("tool_errors").get(0).get("error").asString()).isEqualTo("REJECTED");
            assertThat(client.history()).anySatisfy(m -> {
                assertThat(m.get("type").asString()).isEqualTo("agent.status");
                assertThat(m.get("state").asString()).isEqualTo("WAITING_APPROVAL");
                assertThat(m.get("detail").asString()).isEqualTo("fake_danger");
            });

            List<ChatMessage> saved = chatMessageRepository.findByMpidOrderBySeqAsc(chatId);
            AgentMessage tool = saved.stream().filter(m -> m.getRole() == Role.TOOL)
                    .map(m -> codec.decode(m.getRole(), m.getJsonText())).findFirst().orElseThrow();
            assertThat(tool.result()).contains("\"error\":\"REJECTED\"").contains("실행하지 않았습니다(변경 없음)");
            assertThat(fakeTool("fake_danger").calls()).isEmpty();
        }
    }

    @Test
    void 위험_도구_승인하면_실행() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_danger", "{}")))
                .reply(ModelReply.text("실행 완료"));
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            start(client);
            client.send("{\"type\":\"chat.send\",\"text\":\"실행\"}");
            JsonNode req = client.await("tool.approval_request");
            client.send("{\"type\":\"approval.response\",\"approval_id\":\"" + req.get("approval_id").asString()
                    + "\",\"approved\":true}");

            JsonNode reply = client.await("chat.reply");
            assertThat(reply.get("text").asString()).isEqualTo("실행 완료");
            assertThat(reply.get("changes")).hasSize(1);
            assertThat(reply.get("changes").get(0).get("name").asString()).isEqualTo("fake_danger");
            assertThat(reply.get("tool_errors")).isEmpty();
            assertThat(fakeTool("fake_danger").calls()).hasSize(1);
        }
    }

    @Test
    void 잘못된_메시지와_세션_오류_코드() throws Exception {
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            client.send("not json");
            assertThat(client.await("error").get("code").asString()).isEqualTo("INVALID_MESSAGE");
            client.send("{\"type\":\"unknown\"}");
            assertThat(client.await("error").get("code").asString()).isEqualTo("INVALID_MESSAGE");
            client.send("{\"type\":\"session.start\",\"chat_id\":999999}");
            assertThat(client.await("error").get("code").asString()).isEqualTo("CHAT_NOT_FOUND");
            client.send("{\"type\":\"session.start\",\"model\":\"nope\"}");
            assertThat(client.await("error").get("code").asString()).isEqualTo("MODEL_NOT_FOUND");

            start(client);
            client.send("{\"type\":\"session.start\"}");
            assertThat(client.await("error").get("code").asString()).isEqualTo("SESSION_ALREADY_STARTED");
            client.send("{\"type\":\"chat.send\"}");
            assertThat(client.await("error").get("code").asString()).isEqualTo("INVALID_MESSAGE");
        }
    }

    @Test
    void 기존_대화_이어가기() throws Exception {
        fakeModel.reply(ModelReply.text("첫 답")).reply(ModelReply.text("이어진 답"));
        long chatId;
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            chatId = start(client).get("chat_id").asLong();
            client.send("{\"type\":\"chat.send\",\"text\":\"첫 질문\"}");
            client.await("chat.reply");
        }
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            client.send("{\"type\":\"session.start\",\"chat_id\":" + chatId + "}");
            assertThat(client.await("session.started").get("chat_id").asLong()).isEqualTo(chatId);
            client.send("{\"type\":\"chat.send\",\"text\":\"이어서\"}");
            assertThat(client.await("chat.reply").get("text").asString()).isEqualTo("이어진 답");
        }
        assertThat(fakeModel.invocations().get(1).history()).extracting(AgentMessage::text)
                .containsExactly("첫 질문", "첫 답", "이어서");
    }

    @Test
    void 모델_서버_장애는_MODEL_UNAVAILABLE() throws Exception {
        fakeModel.reply(() -> {
            throw new com.personalagent.model.exception.ModelUnavailableException("down");
        });
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            start(client);
            client.send("{\"type\":\"chat.send\",\"text\":\"hi\"}");
            assertThat(client.await("error").get("code").asString()).isEqualTo("MODEL_UNAVAILABLE");
        }
    }

    @Test
    void 실시간_답변_chat_delta를_원한_클라이언트는_조각과_진행을_받고_최종은_chat_reply() throws Exception {
        fakeModel.streaming(true).reply(ModelReply.text("안녕하세요 반가워요"));
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            client.send("{\"type\":\"session.start\",\"chat_id\":null,"
                    + "\"client\":{\"type\":\"web\",\"features\":[\"chat.delta\",\"unknown\"]}}");
            client.await("session.started");

            client.send("{\"type\":\"chat.send\",\"text\":\"안녕\"}");
            JsonNode reply = client.await("chat.reply");

            assertThat(reply.get("text").asString()).isEqualTo("안녕하세요 반가워요");
            StringBuilder drafted = new StringBuilder();
            List<String> details = new java.util.ArrayList<>();
            for (JsonNode m : client.history()) {
                if ("chat.delta".equals(m.get("type").asString())) {
                    assertThat(m.get("draft_id").asInt()).isEqualTo(1);
                    drafted.append(m.get("text").asString());
                } else if ("agent.status".equals(m.get("type").asString()) && m.hasNonNull("detail")) {
                    details.add(m.get("detail").asString());
                }
            }
            assertThat(drafted.toString()).isEqualTo("안녕하세요 반가워요");
            assertThat(details).contains("입력 읽는 중");
            assertThat(details).anySatisfy(d -> assertThat(d).startsWith("답변 작성 중 · "));
        }
    }

    @Test
    void 실시간_답변을_선언하지_않은_클라이언트는_chat_delta를_받지_않음() throws Exception {
        fakeModel.streaming(true).reply(ModelReply.text("안녕하세요"));
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            start(client);
            client.send("{\"type\":\"chat.send\",\"text\":\"안녕\"}");
            client.await("chat.reply");

            assertThat(client.history()).noneMatch(m -> "chat.delta".equals(m.get("type").asString()));
            assertThat(client.history()).anyMatch(m -> "agent.status".equals(m.get("type").asString())
                    && m.hasNonNull("detail") && m.get("detail").asString().equals("입력 읽는 중"));
        }
    }

    @Test
    void 모델_시간_초과는_MODEL_TIMEOUT과_구체적인_메시지() throws Exception {
        fakeModel.reply(() -> {
            throw new com.personalagent.model.exception.ModelTimeoutException("모델 응답이 180초 동안 멈춰 중단했습니다 (첫 응답 전)", null);
        });
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            start(client);
            client.send("{\"type\":\"chat.send\",\"text\":\"안녕\"}");
            JsonNode error = client.await("error");

            assertThat(error.get("code").asString()).isEqualTo("MODEL_TIMEOUT");
            assertThat(error.get("message").asString()).isEqualTo("모델 응답이 180초 동안 멈춰 중단했습니다 (첫 응답 전)");
        }
    }

    @Test
    void S1_실행_중_chat_steer는_다음_모델_호출에_들어가_저장되고_실행_중이_아니면_STEER_NOT_APPLIED() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        fakeModel.reply(() -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ModelReply.text("긴 답");
        }).reply(ModelReply.text("짧은 답"));
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            JsonNode started = start(client);
            assertThat(started.get("features").valueStream().map(JsonNode::asString).toList()).contains("chat.steer");
            long chatId = started.get("chat_id").asLong();

            client.send("{\"type\":\"chat.steer\",\"text\":\"이른 말\"}");
            JsonNode early = client.await("error");
            assertThat(early.get("code").asString()).isEqualTo("STEER_NOT_APPLIED");
            assertThat(early.get("message").asString()).contains("이른 말");

            client.send("{\"type\":\"chat.send\",\"text\":\"설명해줘\"}");
            client.await("agent.status");
            client.send("{\"type\":\"chat.steer\",\"text\":\"짧게 해줘\"}");
            // 한 연결의 메시지는 차례로 처리하므로, 목록 응답이 오면 끼워 넣기도 처리된 것이다
            client.send("{\"type\":\"chat.list\"}");
            client.await("chat.list.result");
            release.countDown();

            assertThat(client.await("chat.reply").get("text").asString()).isEqualTo("짧은 답");
            assertThat(client.history()).filteredOn(m -> "agent.status".equals(m.get("type").asString()))
                    .extracting(m -> m.get("detail").asString(null)).contains("끼워 넣은 메시지 반영");
            assertThat(fakeModel.invocations().get(1).history().getLast().text()).isEqualTo("짧게 해줘");
            List<ChatMessage> saved = chatMessageRepository.findByMpidOrderBySeqAsc(chatId);
            assertThat(saved).extracting(ChatMessage::getRole)
                    .containsExactly(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT);
            assertThat(codec.decode(Role.USER, saved.get(2).getJsonText()).text()).isEqualTo("짧게 해줘");
        }
    }

    private static JsonNode start(TestWsClient client) throws Exception {
        client.send("{\"type\":\"session.start\",\"chat_id\":null}");
        return client.await("session.started");
    }
}
