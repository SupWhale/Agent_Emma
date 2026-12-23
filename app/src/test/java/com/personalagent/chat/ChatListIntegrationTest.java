package com.personalagent.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.repository.ChatRepository;
import com.personalagent.chat.service.ChatService;
import com.personalagent.chat.service.MessageService;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.ws.TestWsClient;

import tools.jackson.databind.JsonNode;

/** 대화 목록·이어가기 (H1~H6). */
class ChatListIntegrationTest extends IntegrationTestSupport {

    @LocalServerPort
    int port;
    @Autowired
    ChatService chatService;
    @Autowired
    MessageService messageService;
    @Autowired
    ChatRepository chatRepository;
    @Autowired
    JdbcTemplate jdbc;

    /** 테스트마다 고유한 작업 폴더 키 (다른 테스트의 대화와 섞이지 않게 목록을 이 키로 거름). */
    static String newKey() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    Long chatWithMessages(String user, String clientType, String key, String... userTexts) {
        Long chatId = chatService.create(user, clientType, "proj", key).getPid();
        for (String t : userTexts) {
            messageService.append(chatId, AgentMessage.user(t), user);
            messageService.append(chatId, AgentMessage.assistant("답: " + t, List.of()), "main");
        }
        return chatId;
    }

    JsonNode list(TestWsClient c, String extra) throws Exception {
        c.send("{\"type\":\"chat.list\"" + extra + "}");
        return c.await("chat.list.result");
    }

    @Test
    void H1_최근_활동순_다른_사용자와_빈_대화_제외_페이지() throws Exception {
        String key = newKey();
        Long a = chatWithMessages("owner", "cli", key, "첫 번째");
        Long b = chatWithMessages("owner", "cli", key, "두 번째");
        Long c = chatWithMessages("owner", "cli", key, "세 번째", "추가 질문");
        chatService.create("owner", "cli", "proj", key);                 // 빈 대화
        chatWithMessages("other", "cli", key, "남의 대화");              // 다른 사용자

        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {   // 세션 시작 전에 조회
            JsonNode all = list(client, ",\"workspace_key\":\"" + key + "\"");
            assertThat(all.get("items").valueStream().map(i -> i.get("chat_id").asLong()).toList())
                    .containsExactly(c, b, a);
            JsonNode first = all.get("items").get(0);
            assertThat(first.get("title").asString()).isEqualTo("세 번째");
            assertThat(first.get("message_count").asLong()).isEqualTo(4);
            assertThat(first.get("client_type").asString()).isEqualTo("cli");
            assertThat(first.get("workspace_name").asString()).isEqualTo("proj");
            assertThat(first.get("updated_at").asString()).endsWith("+09:00");
            assertThat(first.get("running").asBoolean()).isFalse();
            assertThat(all.get("has_more").asBoolean()).isFalse();

            JsonNode page = list(client, ",\"workspace_key\":\"" + key + "\",\"limit\":2,\"offset\":1");
            assertThat(page.get("items").valueStream().map(i -> i.get("chat_id").asLong()).toList())
                    .containsExactly(b, a);
            JsonNode firstPage = list(client, ",\"workspace_key\":\"" + key + "\",\"limit\":2");
            assertThat(firstPage.get("has_more").asBoolean()).isTrue();
        }
    }

    @Test
    void H2_유형_필터와_cli_세션의_작업_폴더_키_저장() throws Exception {
        String key = newKey();
        Long cli = chatWithMessages("owner", "cli", key, "cli 대화");
        chatWithMessages("owner", "web", key, "web 대화");

        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            JsonNode onlyCli = list(client, ",\"workspace_key\":\"" + key + "\",\"client_type\":\"cli\"");
            assertThat(onlyCli.get("items").valueStream().map(i -> i.get("chat_id").asLong()).toList())
                    .containsExactly(cli);

            client.send("{\"type\":\"chat.list\",\"client_type\":\"desktop\"}");
            assertThat(client.await("error").get("code").asString()).isEqualTo("INVALID_MESSAGE");

            String newKey = newKey();
            client.send("{\"type\":\"session.start\",\"client\":{\"type\":\"cli\",\"protocol\":2,\"tools\":[],"
                    + "\"workspace\":{\"name\":\"p\",\"key\":\"" + newKey + "\"}}}");
            long chatId = client.await("session.started").get("chat_id").asLong();
            assertThat(chatRepository.findById(chatId)).hasValueSatisfying(ch ->
                    assertThat(ch.getWorkspaceKey()).isEqualTo(newKey));
        }
        // 형식이 맞지 않는 키는 저장하지 않음
        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            client.send("{\"type\":\"session.start\",\"client\":{\"type\":\"cli\",\"protocol\":2,\"tools\":[],"
                    + "\"workspace\":{\"name\":\"p\",\"key\":\"../not-hex\"}}}");
            long chatId = client.await("session.started").get("chat_id").asLong();
            assertThat(chatRepository.findById(chatId)).hasValueSatisfying(ch ->
                    assertThat(ch.getWorkspaceKey()).isNull());
        }
    }

    @Test
    void H3_첫_사용자_메시지가_제목_공백_정리_100자_이후_불변() {
        Long chatId = chatService.create("owner").getPid();
        messageService.append(chatId, AgentMessage.user("  여러\n줄의\t\t질문입니다  " + "가".repeat(200)), "owner");
        messageService.append(chatId, AgentMessage.user("두 번째 질문"), "owner");

        String title = chatRepository.findById(chatId).orElseThrow().getTitle();
        assertThat(title).startsWith("여러 줄의 질문입니다 가").hasSize(100);
    }

    @Test
    void H4_V3_백필은_기존_대화_제목을_첫_사용자_메시지로_채움() throws Exception {
        Long chatId = chatWithMessages("owner", "web", newKey(), "백필 대상 질문", "두 번째");
        jdbc.update("UPDATE chat SET title = NULL WHERE pid = ?", chatId);   // V3 이전 데이터 상태

        String sql = new ClassPathResource("db/migration/V3__chat_list.sql").getContentAsString(StandardCharsets.UTF_8);
        jdbc.execute(sql.substring(sql.indexOf("UPDATE chat c")).replace(";", ""));

        assertThat(chatRepository.findById(chatId).orElseThrow().getTitle()).isEqualTo("백필 대상 질문");
    }

    @Test
    void H5_이력은_질문과_텍스트_답변만_최근_N개_시간순_세션_필요() throws Exception {
        Long chatId = chatService.create("owner").getPid();
        messageService.append(chatId, AgentMessage.user("q1"), "owner");
        messageService.append(chatId, AgentMessage.assistant(null,
                List.of(new com.personalagent.model.dto.ToolCallRequest("c1", "fake_tool", "{}"))), "main");
        messageService.append(chatId, AgentMessage.tool("c1", "fake_tool", "도구 결과"), "fake_tool");
        messageService.append(chatId, AgentMessage.assistant("a1", List.of()), "main");
        messageService.append(chatId, AgentMessage.user("q2"), "owner");
        messageService.append(chatId, AgentMessage.assistant("a2", List.of()), "main");

        try (TestWsClient client = TestWsClient.connect(port, "test-token")) {
            client.send("{\"type\":\"chat.history\"}");
            assertThat(client.await("error").get("code").asString()).isEqualTo("SESSION_NOT_STARTED");

            client.send("{\"type\":\"session.start\",\"chat_id\":" + chatId + "}");
            client.await("session.started");
            client.send("{\"type\":\"chat.history\",\"limit\":3}");
            JsonNode history = client.await("chat.history.result");
            assertThat(history.get("chat_id").asLong()).isEqualTo(chatId);
            assertThat(history.get("messages").valueStream().map(m -> m.get("role").asString() + ":" + m.get("text").asString())
                    .toList()).containsExactly("assistant:a1", "user:q2", "assistant:a2");
        }
    }

    @Test
    void H6_같은_대화를_두_연결에서_동시에_보내면_BUSY_목록에는_running() throws Exception {
        String key = newKey();
        Long chatId = chatWithMessages("owner", "web", key, "기존");
        CountDownLatch release = new CountDownLatch(1);
        fakeModel.reply(() -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ModelReply.text("느린 답");
        }).reply(ModelReply.text("바로 다음 답"));
        try (TestWsClient a = TestWsClient.connect(port, "test-token");
             TestWsClient b = TestWsClient.connect(port, "test-token")) {
            a.send("{\"type\":\"session.start\",\"chat_id\":" + chatId + "}");
            a.await("session.started");
            b.send("{\"type\":\"session.start\",\"chat_id\":" + chatId + "}");
            b.await("session.started");

            a.send("{\"type\":\"chat.send\",\"text\":\"첫 요청\"}");
            a.await("agent.status");
            b.send("{\"type\":\"chat.send\",\"text\":\"동시 요청\"}");
            assertThat(b.await("error").get("code").asString()).isEqualTo("BUSY");

            JsonNode listed = list(b, ",\"workspace_key\":\"" + key + "\"");
            assertThat(listed.get("items").get(0).get("running").asBoolean()).isTrue();

            release.countDown();
            assertThat(a.await("chat.reply").get("text").asString()).isEqualTo("느린 답");
            // 결과를 받자마자 보낸 요청도 받아들이고, 목록에서도 바로 진행 중이 아님 (잠금은 결과를 보내기 전에 풀림)
            a.send("{\"type\":\"chat.send\",\"text\":\"바로 다음 요청\"}");
            assertThat(a.await("chat.reply").get("text").asString()).isEqualTo("바로 다음 답");
            JsonNode after = list(b, ",\"workspace_key\":\"" + key + "\"");
            assertThat(after.get("items").get(0).get("running").asBoolean()).isFalse();
        }
    }
}
