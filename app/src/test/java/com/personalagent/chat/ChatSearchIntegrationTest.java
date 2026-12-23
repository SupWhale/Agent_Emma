package com.personalagent.chat;

import static com.personalagent.mcp.McpTestClient.args;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.dto.ChatListQuery;
import com.personalagent.chat.dto.ChatSummary;
import com.personalagent.chat.service.ChatService;
import com.personalagent.chat.service.MessageService;
import com.personalagent.chat.tool.ChatReadTool;
import com.personalagent.chat.tool.ChatSearchTool;
import com.personalagent.mcp.McpTestClient;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.Role;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.ws.TestWsClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** H1·H2: 대화 검색·읽기와 목록의 query (docs/design/memory-skills-design.md 6장). 다른 테스트와 겹치지 않는 낱말을 쓴다. */
class ChatSearchIntegrationTest extends IntegrationTestSupport {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String USER = "owner";

    @LocalServerPort
    int port;
    @Autowired
    ChatService chatService;
    @Autowired
    MessageService messageService;
    @Autowired
    ChatSearchTool searchTool;
    @Autowired
    ChatReadTool readTool;

    Long build;
    Long other;
    String tag;

    @BeforeEach
    void data() {
        tag = "검색표식" + System.nanoTime();
        build = chatService.create(USER, "cli", "proj").getPid();
        messageService.append(build, AgentMessage.user("ThirstSwap 빌드 방법 알려줘 " + tag), USER);
        messageService.append(build, AgentMessage.assistant("tools\\build\\deploy.ps1을 쓰세요. 진행률 50%_완료 " + tag,
                List.of()), "main");
        messageService.append(build, AgentMessage.user("고마워"), USER);
        other = chatService.create(USER, "web", null).getPid();
        messageService.append(other, AgentMessage.user("다른 이야기 " + tag), USER);
    }

    @Test
    void H1_낱말이_모두_든_메시지를_최신순으로_대소문자_무시_와일드카드는_글자로() {
        List<ChatService.SearchHit> hits = chatService.search(USER, tag, 10);
        assertThat(hits).extracting(ChatService.SearchHit::chatId).containsExactly(other, build, build);
        assertThat(chatService.search(USER, "thirstswap " + tag, 10)).singleElement().satisfies(h -> {
            assertThat(h.chatId()).isEqualTo(build);
            assertThat(h.role()).isEqualTo(Role.USER);
            assertThat(h.title()).startsWith("ThirstSwap 빌드");
            assertThat(h.snippet()).contains("ThirstSwap 빌드 방법");
        });
        assertThat(chatService.search(USER, "50%_완료 " + tag, 10)).singleElement()
                .satisfies(h -> assertThat(h.role()).isEqualTo(Role.ASSISTANT));
        assertThat(chatService.search(USER, "5_% " + tag, 10)).isEmpty();
        assertThat(chatService.search("someone-else", tag, 10)).isEmpty();
    }

    @Test
    void H1_도구는_JSON으로_검색하고_around로_앞뒤를_읽음() throws Exception {
        JsonNode found = JSON.readTree(searchTool.execute(JSON.readTree("{\"query\":\"deploy " + tag + "\"}"),
                new ToolContext("s1", null, build)));
        JsonNode hit = found.get("results").get(0);
        assertThat(hit.get("chat_id").asLong()).isEqualTo(build);
        assertThat(hit.get("role").asString()).isEqualTo("assistant");
        assertThat(hit.get("current").asBoolean()).isTrue();

        JsonNode read = JSON.readTree(readTool.execute(JSON.readTree("{\"chat_id\":" + build + ",\"around\":"
                + hit.get("seq").asInt() + ",\"limit\":1}"), new ToolContext("s1", null)));
        assertThat(read.get("messages")).singleElement()
                .satisfies(m -> assertThat(m.get("text").asString()).startsWith("tools\\build\\deploy.ps1"));
        JsonNode recent = JSON.readTree(readTool.execute(JSON.readTree("{\"chat_id\":" + build + "}"), new ToolContext("s1", null)));
        assertThat(recent.get("messages")).hasSize(3);
    }

    @Test
    void H2_대화_목록의_query는_그런_메시지가_있는_대화만() throws Exception {
        assertThat(chatService.list(USER, new ChatListQuery(null, null, 20, 0, "빌드 " + tag)).items())
                .extracting(ChatSummary::chatId).containsExactly(build);
        assertThat(chatService.list(USER, new ChatListQuery(null, null, 20, 0, "없는낱말" + tag)).items()).isEmpty();

        JsonNode mcp = new McpTestClient(port, "mcp-test-token").ok("list_chats", args("query", tag));
        assertThat(mcp.get("items")).extracting(i -> i.get("chat_id").asLong()).containsExactlyInAnyOrder(build, other);

        try (TestWsClient c = TestWsClient.connect(port, "test-token")) {
            c.send("{\"type\":\"chat.list\",\"query\":\"다른 " + tag + "\"}");
            assertThat(c.await("chat.list.result").get("items")).singleElement()
                    .satisfies(i -> assertThat(i.get("chat_id").asLong()).isEqualTo(other));
        }
    }
}
