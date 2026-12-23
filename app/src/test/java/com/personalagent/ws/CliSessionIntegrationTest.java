package com.personalagent.ws;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.chat.repository.ChatRepository;
import com.personalagent.chat.support.MessageJsonCodec;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.orchestrator.service.RunningSessions;

import tools.jackson.databind.JsonNode;

/** CLI 로컬 에이전트 서버 시나리오 (X1~X10). TestWsClient가 CLI 역할을 한다. */
class CliSessionIntegrationTest extends IntegrationTestSupport {

    private static final String CLI_START = """
            {"type":"session.start","chat_id":null,"client":{"type":"cli","version":"0.1.0","protocol":2,
             "tools":["file_list","file_read","file_write","file_edit","file_search","shell_exec","bogus"],
             "workspace":{"name":"my-project","os":"darwin","shell":"/bin/zsh"}}}""";
    private static final List<String> CLIENT_TOOLS =
            List.of("file_list", "file_read", "file_write", "file_edit", "file_search", "shell_exec");

    @LocalServerPort
    int port;
    @Autowired
    ChatMessageRepository chatMessageRepository;
    @Autowired
    ChatRepository chatRepository;
    @Autowired
    MessageJsonCodec codec;
    @Autowired
    RunningSessions runningSessions;
    @Autowired
    com.personalagent.common.support.RequestClocks clocks;

    @Test
    void X1_cli_세션은_로컬_도구_정의와_서버_ssh_exec_worker를_모델에_노출() throws Exception {
        fakeModel.reply(ModelReply.text("안녕"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            JsonNode started = start(cli);
            assertThat(texts(started.get("client_tools"))).containsExactlyElementsOf(CLIENT_TOOLS);
            assertThat(started.get("limits").get("max_output_chars").asInt()).isEqualTo(8000);
            assertThat(started.get("limits").get("approval_timeout_sec").asLong()).isEqualTo(3);
            assertThat(chatRepository.findById(started.get("chat_id").asLong())).hasValueSatisfying(c -> {
                assertThat(c.getClientType()).isEqualTo("cli");
                assertThat(c.getWorkspaceName()).isEqualTo("my-project");
            });

            cli.send("{\"type\":\"chat.send\",\"text\":\"hi\"}");
            cli.await("chat.reply");
        }
        var invocation = fakeModel.invocations().getFirst();
        assertThat(invocation.systemPrompt()).contains("\"my-project\"").contains("darwin").contains("/bin/zsh");
        List<String> names = invocation.tools().stream().map(ToolDefinition::name).toList();
        assertThat(names).containsAll(CLIENT_TOOLS)
                .contains("ssh_exec", "worker_file", "worker_server")
                .doesNotContain("bogus")
                .doesNotHaveDuplicates();
        assertThat(invocation.tools()).filteredOn(d -> d.name().equals("file_read"))
                .singleElement().satisfies(d -> assertThat(d.description()).contains("사용자 PC"));
    }

    @Test
    void X2_로컬_도구_결과를_TOOL_메시지로_저장() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_read", "{\"path\":\"a.txt\"}")))
                .reply(ModelReply.text("읽었습니다"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            long chatId = start(cli).get("chat_id").asLong();
            cli.send("{\"type\":\"chat.send\",\"text\":\"a.txt 읽어줘\"}");

            JsonNode exec = cli.await("tool.execute");
            assertThat(exec.get("tool_name").asString()).isEqualTo("file_read");
            assertThat(exec.get("arguments").asString()).isEqualTo("{\"path\":\"a.txt\"}");
            assertThat(exec.get("dangerous").asBoolean()).isFalse();
            assertThat(exec.get("timeout_sec").asLong()).isEqualTo(1);
            result(cli, exec, "hello local");

            assertThat(cli.await("chat.reply").get("text").asString()).isEqualTo("읽었습니다");
            assertThat(toolResults(chatId)).containsExactly("hello local");
        }
        assertThat(fakeTools.stream().allMatch(t -> t.calls().isEmpty())).isTrue();
    }

    @Test
    void X3_클라이언트_오류는_ToolErrors로_변환하고_잘못된_코드는_FAILED() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(
                        new ToolCallRequest("c1", "file_read", "{\"path\":\"../x\"}"),
                        new ToolCallRequest("c2", "file_list", "{}")))
                .reply(ModelReply.text("끝"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            long chatId = start(cli).get("chat_id").asLong();
            cli.send("{\"type\":\"chat.send\",\"text\":\"x\"}");
            error(cli, cli.await("tool.execute"), "PATH_NOT_ALLOWED", "밖의 경로");
            error(cli, cli.await("tool.execute"), "bad code!", "이상한 코드");
            cli.await("chat.reply");

            assertThat(toolResults(chatId)).containsExactly(
                    "{\"error\":\"PATH_NOT_ALLOWED\",\"message\":\"밖의 경로\"}",
                    "{\"error\":\"FAILED\",\"message\":\"이상한 코드\"}");
        }
    }

    @Test
    void X4_클라이언트가_응답하지_않으면_tool_cancel_후_CLIENT_TIMEOUT() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_list", "{}")))
                .reply(ModelReply.text("응답이 없네요"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            long chatId = start(cli).get("chat_id").asLong();
            cli.send("{\"type\":\"chat.send\",\"text\":\"목록\"}");
            String executionId = cli.await("tool.execute").get("execution_id").asString();

            assertThat(cli.await("tool.cancel").get("execution_id").asString()).isEqualTo(executionId);
            cli.await("chat.reply");
            assertThat(toolResults(chatId).getFirst()).contains("\"error\":\"CLIENT_TIMEOUT\"");
        }
    }

    @Test
    void X5_위험한_로컬_도구는_서버_승인_없이_dangerous로_전달() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(
                        new ToolCallRequest("c1", "file_write", "{\"path\":\"a.txt\",\"content\":\"x\"}")))
                .reply(ModelReply.text("썼습니다"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            start(cli);
            cli.send("{\"type\":\"chat.send\",\"text\":\"써줘\"}");
            JsonNode exec = cli.await("tool.execute");
            assertThat(exec.get("dangerous").asBoolean()).isTrue();
            assertThat(exec.get("timeout_sec").asLong()).isEqualTo(1 + 3);   // file-timeout + approval-timeout
            result(cli, exec, "{\"written_bytes\":1}");
            cli.await("chat.reply");

            assertThat(cli.history()).noneMatch(m -> m.get("type").asString().equals("tool.approval_request"));
        }
    }

    @Test
    void X6_다른_세션이나_모르는_execution_id의_결과는_무시() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_read", "{\"path\":\"a\"}")))
                .reply(ModelReply.text("끝"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token");
             TestWsClient other = TestWsClient.connect(port, "test-token")) {
            long chatId = start(cli).get("chat_id").asLong();
            start(other);
            cli.send("{\"type\":\"chat.send\",\"text\":\"읽어\"}");
            JsonNode exec = cli.await("tool.execute");

            result(other, exec, "hijacked");
            cli.send("{\"type\":\"tool.result\",\"execution_id\":\"unknown\",\"result\":\"nope\"}");
            cli.send("{\"type\":\"tool.result\",\"execution_id\":\"" + exec.get("execution_id").asString()
                    + "\",\"result\":123}");
            result(cli, exec, "real");
            cli.await("chat.reply");

            assertThat(toolResults(chatId)).containsExactly("real");
        }
    }

    @Test
    void X7_chat_cancel이면_CANCELLED이고_다음_요청에서_누락_도구를_보정() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "shell_exec", "{\"command\":\"sleep 100\"}")))
                .reply(ModelReply.text("다음 답"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            JsonNode started = start(cli);
            long chatId = started.get("chat_id").asLong();
            cli.send("{\"type\":\"chat.send\",\"text\":\"오래 걸리는 명령\"}");
            cli.await("tool.execute");
            cli.send("{\"type\":\"chat.cancel\"}");

            assertThat(cli.await("error").get("code").asString()).isEqualTo("CANCELLED");
            awaitNotRunning(started.get("session_id").asString());

            cli.send("{\"type\":\"chat.send\",\"text\":\"다시\"}");
            assertThat(cli.await("chat.reply").get("text").asString()).isEqualTo("다음 답");
            assertThat(toolResults(chatId)).singleElement().asString().contains("INTERRUPTED");
        }
    }

    @Test
    void X8_실행_대기_중_연결이_끊기면_요청을_취소() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_list", "{}")))
                .otherwise(() -> ModelReply.text("호출되면 안 됨"));
        String sessionId;
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            sessionId = start(cli).get("session_id").asString();
            cli.send("{\"type\":\"chat.send\",\"text\":\"목록\"}");
            cli.await("tool.execute");
        }
        awaitNotRunning(sessionId);
        Thread.sleep(300);
        assertThat(fakeModel.invocations()).hasSize(1);
    }

    @Test
    void X9_cli_세션의_worker_file은_로컬_도구로_실행() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_file", "{\"task\":\"목록 확인\"}")))
                .reply(ModelReply.toolCalls(new ToolCallRequest("w1", "file_list", "{}")))
                .reply(ModelReply.text("빈 폴더입니다"))
                .reply(ModelReply.text("최종"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            long chatId = start(cli).get("chat_id").asLong();
            cli.send("{\"type\":\"chat.send\",\"text\":\"정리해줘\"}");
            JsonNode exec = cli.await("tool.execute");
            assertThat(exec.get("tool_name").asString()).isEqualTo("file_list");
            result(cli, exec, "[]");

            assertThat(cli.await("chat.reply").get("text").asString()).isEqualTo("최종");
            assertThat(toolResults(chatId)).containsExactly("빈 폴더입니다");
        }
        assertThat(fakeModel.invocations().get(1).tools()).filteredOn(d -> d.name().equals("file_list"))
                .singleElement().satisfies(d -> assertThat(d.description()).contains("사용자 PC"));
    }

    @Test
    void X10_cli_세션의_ssh_exec는_서버_승인_흐름과_tool_activity() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(
                        new ToolCallRequest("c1", "ssh_exec", "{\"host\":\"home-server\",\"command\":\"df -h\"}")))
                .reply(ModelReply.text("거절되었습니다"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            long chatId = start(cli).get("chat_id").asLong();
            cli.send("{\"type\":\"chat.send\",\"text\":\"디스크\"}");

            JsonNode activity = cli.await("tool.activity");
            assertThat(activity.get("tool_name").asString()).isEqualTo("ssh_exec");
            assertThat(activity.get("location").asString()).isEqualTo("server");
            JsonNode req = cli.await("tool.approval_request");
            cli.send("{\"type\":\"approval.response\",\"approval_id\":\"" + req.get("approval_id").asString()
                    + "\",\"approved\":false}");

            cli.await("chat.reply");
            assertThat(toolResults(chatId).getFirst()).contains("REJECTED");
        }
    }

    @Test
    void 잘못된_client_정보는_INVALID_MESSAGE() throws Exception {
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            cli.send("{\"type\":\"session.start\",\"client\":{\"type\":\"cli\",\"protocol\":1}}");
            assertThat(cli.await("error").get("code").asString()).isEqualTo("INVALID_MESSAGE");
            cli.send("{\"type\":\"session.start\",\"client\":{\"type\":\"desktop\"}}");
            assertThat(cli.await("error").get("code").asString()).isEqualTo("INVALID_MESSAGE");
            cli.send("{\"type\":\"session.start\",\"client\":{\"type\":\"web\"}}");
            assertThat(texts(cli.await("session.started").get("client_tools"))).isEmpty();
        }
    }

    @Test
    void B4_process_exited면_시작한_대화에_알림을_남기고_보낸_연결을_뺀_연결에_chat_notice() throws Exception {
        fakeModel.reply(ModelReply.text("안녕"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token");
             TestWsClient web = TestWsClient.connect(port, "test-token")) {
            cli.send(CLI_START.replace("\"shell_exec\",", "\"shell_exec\",\"process\","));
            JsonNode started = cli.await("session.started");
            assertThat(texts(started.get("client_tools"))).contains("process");
            assertThat(texts(started.get("features"))).contains("process.exited");
            long chatId = started.get("chat_id").asLong();
            cli.send("{\"type\":\"chat.send\",\"text\":\"hi\"}");
            cli.await("chat.reply");
            web.send("{\"type\":\"session.start\",\"chat_id\":" + chatId + "}");
            assertThat(texts(web.await("session.started").get("features"))).doesNotContain("process.exited");

            cli.send("""
                    {"type":"process.exited","chat_id":%d,"process_id":"p1","command":"npm run build","exit_code":0,
                     "error":null,"elapsed_sec":192,"output_tail":"BUILD OK","output_file":null}""".formatted(chatId));

            JsonNode notice = web.await("chat.notice");
            assertThat(notice.get("text").asString())
                    .isEqualTo("⏹ 백그라운드 명령 p1 끝남 (exit 0, 3분 12초): npm run build\nBUILD OK");
            assertThat(cli.poll("chat.notice", java.time.Duration.ofMillis(500))).isNull();
            assertThat(chatMessageRepository.findByMpidOrderBySeqAsc(chatId)).last()
                    .satisfies(m -> assertThat(m.getRole()).isEqualTo(com.personalagent.model.dto.Role.NOTICE));
        }
        var tools = fakeModel.invocations().getFirst().tools();
        assertThat(tools).extracting(ToolDefinition::name).contains("process");
        assertThat(tools).filteredOn(d -> d.name().equals("shell_exec")).singleElement()
                .satisfies(d -> assertThat(d.inputSchemaJson()).contains("yield_sec"));
    }

    private static JsonNode start(TestWsClient cli) throws Exception {
        cli.send(CLI_START);
        return cli.await("session.started");
    }

    private static void result(TestWsClient cli, JsonNode exec, String result) throws Exception {
        cli.send("{\"type\":\"tool.result\",\"execution_id\":\"" + exec.get("execution_id").asString()
                + "\",\"result\":" + tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(result)
                + "}");
    }

    private static void error(TestWsClient cli, JsonNode exec, String code, String message) throws Exception {
        cli.send("{\"type\":\"tool.result\",\"execution_id\":\"" + exec.get("execution_id").asString()
                + "\",\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}}");
    }

    private List<String> toolResults(long chatId) {
        return chatMessageRepository.findByMpidOrderBySeqAsc(chatId).stream()
                .filter(m -> m.getRole() == Role.TOOL)
                .map(m -> codec.decode(m.getRole(), m.getJsonText()))
                .map(AgentMessage::result)
                .toList();
    }

    private void awaitNotRunning(String sessionId) throws InterruptedException {
        for (int i = 0; i < 100 && runningSessions.isRunning(sessionId); i++) {
            Thread.sleep(50);
        }
        assertThat(runningSessions.isRunning(sessionId)).isFalse();
    }

    private static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }

    private static String approvalState(String executionId, boolean asking) {
        return "{\"type\":\"tool.approval_state\",\"execution_id\":\"" + executionId + "\",\"asking\":" + asking + "}";
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 100 && !condition.getAsBoolean(); i++) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @Test
    void S7_S9_cli는_tool_approval_state를_알고_로컬_승인을_묻는_동안_요청_시계가_멈춤() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "shell_exec", "{\"command\":\"make\"}")))
                .reply(ModelReply.text("빌드했습니다"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token");
             TestWsClient other = TestWsClient.connect(port, "test-token")) {
            JsonNode started = start(cli);
            assertThat(texts(started.get("features"))).contains("tool.approval_state");
            String sessionId = started.get("session_id").asString();
            start(other);
            cli.send("{\"type\":\"chat.send\",\"text\":\"빌드\"}");
            String id = cli.await("tool.execute").get("execution_id").asString();

            // 다른 연결이 보낸 것, 모르는 실행 ID는 무시
            other.send(approvalState(id, true));
            cli.send(approvalState("unknown", true));
            Thread.sleep(300);
            assertThat(clocks.isPaused(sessionId)).isFalse();

            cli.send(approvalState(id, true));
            awaitCondition(() -> clocks.isPaused(sessionId));
            cli.send(approvalState(id, false));
            awaitCondition(() -> !clocks.isPaused(sessionId));

            // 묻는 중에 결과가 와도 실행이 끝나면 풀림
            cli.send(approvalState(id, true));
            awaitCondition(() -> clocks.isPaused(sessionId));
            cli.send("{\"type\":\"tool.result\",\"execution_id\":\"" + id + "\",\"result\":\"ok\"}");
            assertThat(cli.await("chat.reply").get("text").asString()).isEqualTo("빌드했습니다");
            assertThat(clocks.isPaused(sessionId)).isFalse();

            cli.send("{\"type\":\"tool.approval_state\",\"execution_id\":\"" + id + "\"}");
            assertThat(cli.await("error").get("code").asString()).isEqualTo("INVALID_MESSAGE");
        }
    }

    @Test
    void S2_ssh_exec_승인_요청에_위험_경고가_붙고_금지_명령은_묻지_않고_BLOCKED() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "ssh_exec",
                        "{\"host\":\"home-server\",\"command\":\"sudo systemctl stop nginx\"}")))
                .reply(ModelReply.text("거절되었습니다"))
                .reply(ModelReply.toolCalls(new ToolCallRequest("c2", "ssh_exec",
                        "{\"host\":\"home-server\",\"command\":\"rm -rf /\"}")))
                .reply(ModelReply.text("실행하지 않는 명령입니다"));
        try (TestWsClient cli = TestWsClient.connect(port, "test-token")) {
            long chatId = start(cli).get("chat_id").asLong();
            cli.send("{\"type\":\"chat.send\",\"text\":\"nginx 멈춰\"}");
            JsonNode req = cli.await("tool.approval_request");
            assertThat(texts(req.get("warnings")))
                    .containsExactly("관리자 권한으로 실행합니다(sudo)", "서비스 중지(systemctl stop)");
            cli.send("{\"type\":\"approval.response\",\"approval_id\":\"" + req.get("approval_id").asString()
                    + "\",\"approved\":false}");
            cli.await("chat.reply");

            cli.send("{\"type\":\"chat.send\",\"text\":\"다 지워\"}");
            assertThat(cli.await("chat.reply").get("text").asString()).isEqualTo("실행하지 않는 명령입니다");
            assertThat(cli.history().stream().filter(m -> "tool.approval_request".equals(m.get("type").asString())))
                    .hasSize(1);
            assertThat(toolResults(chatId).getLast()).contains("\"error\":\"BLOCKED\"", "승인 요청 전 확인에서 걸려");
            assertThat(fakeModel.invocations().getLast().tools()).isEmpty();
        }
    }
}
