package com.personalagent.mcp.service;

import static com.personalagent.mcp.McpTestClient.args;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.repository.ChatRepository;
import com.personalagent.host.service.HostRegistry;
import com.personalagent.mcp.McpTestClient;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.ws.TestWsClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** MCP 작업을 작업 호스트(pa host)에서 실행 (설계서 mcp-host-design.md 9.1, T1~T12). */
class McpHostIntegrationTest extends IntegrationTestSupport {

    static final String TOKEN = "mcp-test-token";
    static final String KEY = "0123456789abcdef";
    static final List<String> ALL_TOOLS = List.of("file_list", "file_read", "file_search", "file_write", "file_edit",
            "shell_exec");
    static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    int port;
    @Autowired
    ChatRepository chatRepository;
    @Autowired
    HostRegistry hostRegistry;
    @Autowired
    com.personalagent.common.support.RequestClocks clocks;

    McpTestClient mcp;
    final List<TestWsClient> opened = new java.util.ArrayList<>();

    @BeforeEach
    void client() {
        mcp = new McpTestClient(port, TOKEN);
    }

    @AfterEach
    void closeHosts() throws Exception {
        for (TestWsClient c : opened) {
            c.close();
        }
        awaitHosts(0);
    }

    TestWsClient connect() throws Exception {
        TestWsClient c = TestWsClient.connect(port, "test-token");
        opened.add(c);
        return c;
    }

    static String register(String name, String approval, List<String> tools, String key) {
        return JSON.writeValueAsString(args("type", "host.register", "protocol", 2, "version", "0.4.0", "name", name,
                "tools", tools, "workspace", args("name", "proj", "os", "darwin", "shell", "zsh", "key", key),
                "approval", approval));
    }

    /** 등록까지 마친 호스트. */
    TestWsClient host(String name, String approval, List<String> tools) throws Exception {
        TestWsClient c = connect();
        c.send(register(name, approval, tools, KEY));
        c.await("host.registered");
        return c;
    }

    /** 호스트가 받은 tool.execute에 결과로 답한다. */
    static void reply(TestWsClient host, JsonNode exec, String result) throws Exception {
        host.send(JSON.writeValueAsString(args("type", "tool.result", "execution_id",
                exec.get("execution_id").asString(), "result", result)));
    }

    static void replyError(TestWsClient host, JsonNode exec, String code, String message) throws Exception {
        host.send(JSON.writeValueAsString(args("type", "tool.result", "execution_id",
                exec.get("execution_id").asString(), "error", args("code", code, "message", message))));
    }

    /** 승인 전 미리 확인(tool.check)을 지원하는 호스트 (Windows PowerShell). */
    TestWsClient checkingHost(String name) throws Exception {
        TestWsClient c = connect();
        c.send(JSON.writeValueAsString(args("type", "host.register", "protocol", 2, "version", "0.5.0", "name", name,
                "tools", ALL_TOOLS, "workspace", args("name", "proj", "os", "win32", "shell", "powershell", "key", KEY),
                "approval", "caller", "features", List.of("tool.check"))));
        c.await("host.registered");
        return c;
    }

    static void checkResult(TestWsClient host, JsonNode check, Object result) throws Exception {
        host.send(JSON.writeValueAsString(args("type", "tool.check_result", "check_id",
                check.get("check_id").asString(), "result", result)));
    }

    static void checkError(TestWsClient host, JsonNode check, String code, String message) throws Exception {
        host.send(JSON.writeValueAsString(args("type", "tool.check_result", "check_id",
                check.get("check_id").asString(), "error", args("code", code, "message", message))));
    }

    static ModelReply call(String id, String tool, String json) {
        return ModelReply.toolCalls(new ToolCallRequest(id, tool, json));
    }

    /** 다른 스레드에서 MCP 도구 호출 (테스트 스레드가 호스트 역할을 해야 할 때). */
    CompletableFuture<JsonNode> async(String tool, java.util.Map<String, Object> arguments) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return mcp.ok(tool, arguments);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    void awaitHosts(int count) throws InterruptedException {
        for (int i = 0; i < 100 && hostRegistry.list().size() != count; i++) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertThat(hostRegistry.list()).hasSize(count);
    }

    /** 모델이 받은 TOOL 결과들 (마지막 호출의 이력). */
    List<String> toolResults() {
        List<AgentMessage> history = fakeModel.invocations().getLast().history();
        return history.stream().filter(m -> m.role() == Role.TOOL).map(AgentMessage::result).toList();
    }

    @Test
    void T1_등록하면_채택된_도구와_승인_방식을_돌려주고_잘못된_등록은_거절() throws Exception {
        TestWsClient c = connect();
        c.send(register("mac-proj", null, List.of("file_read", "bogus", "shell_exec"), KEY));
        JsonNode ok = c.await("host.registered");
        assertThat(ok.get("name").asString()).isEqualTo("mac-proj");
        assertThat(ok.get("tools").valueStream().map(JsonNode::asString).toList()).containsExactly("file_read", "shell_exec");
        assertThat(ok.get("approval").asString()).isEqualTo("caller");
        assertThat(ok.get("limits").get("max_output_chars").asInt()).isPositive();

        c.send(register("mac-proj", "caller", ALL_TOOLS, KEY));
        assertThat(c.await("error").get("code").asString()).isEqualTo("SESSION_ALREADY_STARTED");
        c.send("{\"type\":\"session.start\",\"chat_id\":null}");
        assertThat(c.await("error").get("code").asString()).isEqualTo("SESSION_ALREADY_STARTED");

        TestWsClient bad = connect();
        bad.send(register("bad name!", "caller", ALL_TOOLS, KEY));
        assertThat(bad.await("error").get("code").asString()).isEqualTo("INVALID_MESSAGE");
        bad.send(register("ok", "auto", ALL_TOOLS, KEY));
        assertThat(bad.await("error").get("message").asString()).contains("approval");
        bad.send(register("ok", "caller", ALL_TOOLS, "xyz"));
        assertThat(bad.await("error").get("message").asString()).contains("workspace.key");
        bad.send(register("ok", "caller", List.of("bogus"), KEY));
        assertThat(bad.await("error").get("message").asString()).contains("도구");
    }

    @Test
    void T2_같은_폴더면_새_연결로_교체_다른_폴더면_거절() throws Exception {
        TestWsClient first = host("mac-proj", "caller", ALL_TOOLS);
        TestWsClient second = host("mac-proj", "caller", ALL_TOOLS);

        assertThat(first.await("error").get("code").asString()).isEqualTo("CLIENT_REPLACED");
        for (int i = 0; i < 50 && first.isOpen(); i++) {
            TimeUnit.MILLISECONDS.sleep(50);
        }
        assertThat(first.isOpen()).isFalse();
        awaitHosts(1);
        assertThat(second.isOpen()).isTrue();

        TestWsClient other = connect();
        other.send(register("mac-proj", "caller", ALL_TOOLS, "fedcba9876543210"));
        JsonNode error = other.await("error");
        assertThat(error.get("code").asString()).isEqualTo("CLIENT_NAME_TAKEN");
        assertThat(error.get("message").asString()).contains("--name");
    }

    @Test
    void T3_list_clients는_연결된_호스트를_보여주고_끊으면_사라짐() throws Exception {
        TestWsClient h = host("mac-proj", "local", List.of("file_read"));

        JsonNode list = mcp.ok("list_clients", args());
        JsonNode c = list.get("clients").get(0);
        assertThat(c.get("name").asString()).isEqualTo("mac-proj");
        assertThat(c.get("workspace").asString()).isEqualTo("proj");
        assertThat(c.get("os").asString()).isEqualTo("darwin");
        assertThat(c.get("approval").asString()).isEqualTo("local");
        assertThat(c.get("tools").valueStream().map(JsonNode::asString).toList()).containsExactly("file_read");
        assertThat(c.get("busy").asBoolean()).isFalse();

        h.close();
        awaitHosts(0);
        assertThat(mcp.ok("list_clients", args()).get("clients")).isEmpty();
    }

    @Test
    void T4_T11_호스트_작업은_로컬_도구를_호스트에서_실행하고_진행을_알림() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_read", "{\"path\":\"a.txt\"}")))
                .reply(ModelReply.text("a.txt에는 hello가 있습니다"));

        JsonNode started = mcp.ok("run_task", args("instruction", "a.txt 읽어줘", "client", "mac-proj",
                "wait_seconds", 0));
        String taskId = started.get("task_id").asString();
        JsonNode exec = h.await("tool.execute");
        assertThat(exec.get("tool_name").asString()).isEqualTo("file_read");
        assertThat(exec.get("dangerous").asBoolean()).isFalse();
        assertThat(exec.has("pre_approved")).isFalse();
        reply(h, exec, "hello");

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("client").asString()).isEqualTo("mac-proj");
        assertThat(toolResults()).containsExactly("hello");
        assertThat(chatRepository.findById(done.get("chat_id").asLong()).orElseThrow().getWorkspaceName())
                .isEqualTo("proj");

        JsonNode finished = h.await("host.task");
        assertThat(h.history()).anySatisfy(m -> {
            assertThat(m.get("type").asString()).isEqualTo("host.task");
            assertThat(m.get("event").asString()).isEqualTo("started");
            assertThat(m.get("instruction").asString()).isEqualTo("a.txt 읽어줘");
        });
        assertThat(finished.get("event").asString()).isEqualTo("finished");
        assertThat(finished.get("status").asString()).isEqualTo("completed");
        assertThat(h.history()).anyMatch(m -> "agent.status".equals(m.get("type").asString()));

        // T11: 호스트 작업 프롬프트에 PC·폴더·OS·셸
        String system = fakeModel.invocations().getFirst().systemPrompt();
        assertThat(system).contains("\"mac-proj\"").contains("\"proj\"").contains("darwin").contains("zsh");
    }

    @Test
    void T5_caller_호스트의_위험_도구는_요청자_승인_뒤_pre_approved로_감() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_write",
                        "{\"path\":\"a.txt\",\"content\":\"x\"}")))
                .reply(ModelReply.text("썼습니다"));

        JsonNode waiting = mcp.ok("run_task", args("instruction", "a.txt 써줘", "client", "mac-proj",
                "wait_seconds", 30));
        assertThat(waiting.get("status").asString()).isEqualTo("waiting_approval");
        assertThat(waiting.get("pending_approval").get("tool_name").asString()).isEqualTo("file_write");
        assertThat(h.poll("tool.execute", Duration.ofMillis(300))).isNull();

        mcp.ok("respond_approval", args("task_id", waiting.get("task_id").asString(), "approval_id",
                waiting.get("pending_approval").get("approval_id").asString(), "approved", true));
        JsonNode exec = h.await("tool.execute");
        assertThat(exec.get("dangerous").asBoolean()).isTrue();
        assertThat(exec.get("pre_approved").asBoolean()).isTrue();
        reply(h, exec, "{\"written_bytes\":1}");

        JsonNode done = mcp.ok("get_task", args("task_id", waiting.get("task_id").asString(), "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("approvals").get(0).get("decided_by").asString()).isEqualTo("caller");
    }

    @Test
    void T5_요청자가_거절하면_호스트에_아무것도_가지_않음() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "shell_exec", "{\"command\":\"rm -rf build\"}")))
                .reply(ModelReply.text("거절되어 실행하지 않았습니다"));

        JsonNode waiting = mcp.ok("run_task", args("instruction", "정리해줘", "client", "mac-proj", "wait_seconds", 30));
        mcp.ok("respond_approval", args("task_id", waiting.get("task_id").asString(), "approval_id",
                waiting.get("pending_approval").get("approval_id").asString(), "approved", false, "reason", "삭제 금지"));
        JsonNode done = mcp.ok("get_task", args("task_id", waiting.get("task_id").asString(), "wait_seconds", 10));

        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("tool_calls").get(0).get("error").asString()).isEqualTo("REJECTED");
        assertThat(h.poll("tool.execute", Duration.ofMillis(300))).isNull();
    }

    @Test
    void T6_local_호스트의_위험_도구는_요청자_승인_없이_호스트가_승인() throws Exception {
        TestWsClient h = host("mac-proj", "local", ALL_TOOLS);
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "shell_exec", "{\"command\":\"ls\"}")))
                .reply(ModelReply.text("사용자가 거절했습니다"));

        String taskId = mcp.ok("run_task", args("instruction", "ls 해줘", "client", "mac-proj", "wait_seconds", 0))
                .get("task_id").asString();
        JsonNode exec = h.await("tool.execute");
        assertThat(exec.get("dangerous").asBoolean()).isTrue();
        assertThat(exec.has("pre_approved")).isFalse();
        replyError(h, exec, "REJECTED", "사용자가 승인하지 않았습니다");

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("approvals")).isEmpty();
        assertThat(done.get("tool_calls").get(0).get("error").asString()).isEqualTo("REJECTED");
    }

    @Test
    void T7_없는_client면_CLIENT_NOT_CONNECTED() throws Exception {
        host("mac-proj", "caller", ALL_TOOLS);

        JsonNode error = mcp.error("run_task", args("instruction", "x", "client", "nobody"));

        assertThat(error.get("code").asString()).isEqualTo("CLIENT_NOT_CONNECTED");
        assertThat(error.get("message").asString()).contains("list_clients").contains("mac-proj");
        assertThat(mcp.error("run_task", args("instruction", "x", "client", "bad name!")).get("code").asString())
                .isEqualTo("INVALID_ARGUMENT");
    }

    @Test
    void T8_같은_호스트에는_작업_하나만() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_read", "{\"path\":\"a\"}")))
                .reply(ModelReply.text("첫 작업 끝"))
                .reply(ModelReply.text("세 번째 작업 끝"));

        String first = mcp.ok("run_task", args("instruction", "첫", "client", "mac-proj", "wait_seconds", 0))
                .get("task_id").asString();
        JsonNode exec = h.await("tool.execute");
        JsonNode busy = mcp.error("run_task", args("instruction", "둘", "client", "mac-proj"));
        assertThat(busy.get("code").asString()).isEqualTo("BUSY");
        assertThat(busy.get("message").asString()).contains(first);
        assertThat(mcp.ok("list_clients", args()).get("clients").get(0).get("task_id").asString()).isEqualTo(first);

        reply(h, exec, "a");
        assertThat(mcp.ok("get_task", args("task_id", first, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");
        JsonNode third = mcp.ok("run_task", args("instruction", "셋", "client", "mac-proj", "wait_seconds", 10));
        assertThat(third.get("status").asString()).isEqualTo("completed");
    }

    @Test
    void T9_실행_중_끊기면_CLIENT_DISCONNECTED이고_재연결하면_다음_호출은_새_연결로() throws Exception {
        TestWsClient first = host("mac-proj", "caller", ALL_TOOLS);
        CountDownLatch reconnected = new CountDownLatch(1);
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_read", "{\"path\":\"a\"}")))
                .reply(() -> {
                    try {
                        reconnected.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return ModelReply.toolCalls(new ToolCallRequest("c2", "file_read", "{\"path\":\"a\"}"));
                })
                .reply(ModelReply.text("다시 읽었습니다"));

        String taskId = mcp.ok("run_task", args("instruction", "a 읽어줘", "client", "mac-proj", "wait_seconds", 0))
                .get("task_id").asString();
        first.await("tool.execute");
        first.close();
        awaitHosts(0);
        TestWsClient second = host("mac-proj", "caller", ALL_TOOLS);
        reconnected.countDown();
        reply(second, second.await("tool.execute"), "again");

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(toolResults()).hasSize(2);
        assertThat(toolResults().get(0)).contains("CLIENT_DISCONNECTED");
        assertThat(toolResults().get(1)).isEqualTo("again");
    }

    @Test
    void T10_읽기_전용_호스트에는_쓰기_도구가_없고_서버_파일_도구도_빠짐() throws Exception {
        host("mac-proj", "caller", List.of("file_list", "file_read", "file_search"));
        fakeModel.reply(ModelReply.text("확인"));

        mcp.ok("run_task", args("instruction", "구조 봐줘", "client", "mac-proj", "wait_seconds", 10));

        List<String> tools = fakeModel.invocations().getFirst().tools().stream().map(ToolDefinition::name).toList();
        assertThat(tools).contains("file_read", "file_list", "file_search", "ssh_exec", "worker_file");
        assertThat(tools).doesNotContain("file_write", "file_edit", "shell_exec");
        assertThat(fakeModel.invocations().getFirst().tools().stream()
                .filter(t -> t.name().equals("file_read")).findFirst().orElseThrow().description())
                .contains("사용자 PC");
    }

    @Test
    void T12_작업이_시작되기_전에_호스트가_사라지면_CLIENT_NOT_CONNECTED로_끝나고_예약이_풀림() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        fakeModel.reply(() -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ModelReply.text("서버 작업 끝");
        });
        String blocking = mcp.ok("run_task", args("instruction", "서버 작업", "wait_seconds", 0)).get("task_id").asString();
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        String queued = mcp.ok("run_task", args("instruction", "PC 작업", "client", "mac-proj", "wait_seconds", 0))
                .get("task_id").asString();
        h.close();
        awaitHosts(0);
        release.countDown();

        assertThat(mcp.ok("get_task", args("task_id", blocking, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");
        JsonNode failed = mcp.ok("get_task", args("task_id", queued, "wait_seconds", 10));
        assertThat(failed.get("status").asString()).isEqualTo("failed");
        assertThat(failed.get("error").get("code").asString()).isEqualTo("CLIENT_NOT_CONNECTED");
        assertThat(hostRegistry.reservedTask("mac-proj")).isEmpty();
    }
    @Test
    void T13_승인_전_확인에서_걸리면_묻지_않고_돌려주고_통과하면_diff와_경고를_보여줌() throws Exception {
        TestWsClient h = checkingHost("win-proj");
        assertThat(mcp.ok("list_clients", args()).get("clients").get(0).get("previews").asBoolean()).isTrue();
        fakeModel.reply(call("c1", "file_edit", "{\"path\":\"a.py\",\"old_str\":\"; ... (rest)\",\"new_str\":\"x\"}"))
                .reply(call("c2", "file_edit", "{\"path\":\"a.py\",\"old_str\":\"y = 2\",\"new_str\":\"y = 3\"}"))
                .reply(ModelReply.text("고쳤습니다"));

        String taskId = mcp.ok("run_task", args("instruction", "a.py 고쳐줘", "client", "win-proj", "wait_seconds", 0))
                .get("task_id").asString();
        JsonNode miss = h.await("tool.check");
        assertThat(miss.get("tool_name").asString()).isEqualTo("file_edit");
        checkError(h, miss, "EDIT_MATCH_ERROR", "old_str과 일치하는 부분이 없습니다");
        checkResult(h, h.await("tool.check"), args("diff",
                "--- a/a.py\n+++ b/a.py\n@@ -1,2 +1,2 @@\n x = 1\n-y = 2\n+y = 3\n", "warnings", List.of("검토할 점")));

        JsonNode waiting = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(waiting.get("status").asString()).isEqualTo("waiting_approval");
        JsonNode pending = waiting.get("pending_approval");
        assertThat(pending.get("diff").asString()).contains("-y = 2", "+y = 3");
        assertThat(pending.get("warnings").get(0).asString()).isEqualTo("검토할 점");
        assertThat(pending.get("arguments").propertyNames()).containsExactly("path");
        // 걸린 첫 수정은 승인을 묻지 않았고 실행되지 않음
        assertThat(waiting.get("approvals")).isEmpty();
        assertThat(waiting.get("tool_calls").get(0).get("error").asString()).isEqualTo("EDIT_MATCH_ERROR");
        assertThat(h.history()).noneMatch(m -> "tool.execute".equals(m.get("type").asString()));
        assertThat(fakeModel.invocations().get(1).history().stream().filter(m -> m.role() == Role.TOOL).findFirst()
                .orElseThrow().result()).contains("EDIT_MATCH_ERROR", "승인 요청 전");

        mcp.ok("respond_approval", args("task_id", taskId, "approval_id", pending.get("approval_id").asString(),
                "approved", true, "wait_seconds", 0));
        JsonNode exec = h.await("tool.execute");
        assertThat(exec.get("pre_approved").asBoolean()).isTrue();
        reply(h, exec, "{\"replaced\":1}");
        assertThat(mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");
    }

    @Test
    void T14_PC가_읽기_전용으로_판정한_명령은_승인_없이_실행하고_approve_read_only_false면_승인_요청() throws Exception {
        TestWsClient h = checkingHost("win-proj");
        fakeModel.reply(call("c1", "shell_exec", "{\"command\":\"Get-ChildItem\"}"))
                .reply(ModelReply.text("목록입니다"))
                .reply(call("c2", "shell_exec", "{\"command\":\"Get-ChildItem\"}"))
                .reply(ModelReply.text("거절되어 실행하지 않았습니다"));

        String first = mcp.ok("run_task", args("instruction", "목록", "client", "win-proj", "wait_seconds", 0))
                .get("task_id").asString();
        checkResult(h, h.await("tool.check"), args("warnings", List.of(), "read_only", true));
        JsonNode exec = h.await("tool.execute");
        assertThat(exec.get("pre_approved").asBoolean()).isTrue();
        reply(h, exec, "{\"exit_code\":0,\"stdout\":\"a\",\"stderr\":\"\"}");
        JsonNode done = mcp.ok("get_task", args("task_id", first, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("approvals")).isEmpty();
        assertThat(done.get("tool_calls").get(0).get("approval").asString()).contains("읽기 전용");
        assertThat(done.get("tool_calls").get(0).get("exit_code").asInt()).isZero();

        String second = mcp.ok("run_task", args("instruction", "목록", "client", "win-proj", "wait_seconds", 0,
                "approve_read_only", false)).get("task_id").asString();
        checkResult(h, h.await("tool.check"), args("warnings", List.of(), "read_only", true));
        JsonNode waiting = mcp.ok("get_task", args("task_id", second, "wait_seconds", 10));
        assertThat(waiting.get("status").asString()).isEqualTo("waiting_approval");
        JsonNode rejected = mcp.ok("respond_approval", args("task_id", second, "approval_id",
                waiting.get("pending_approval").get("approval_id").asString(), "approved", false));
        assertThat(rejected.get("status").asString()).isEqualTo("completed");
    }

    @Test
    void T15_미리_승인한_명령은_바로_실행하고_respond_approval은_다음_승인까지_기다리며_since는_새_기록만() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(call("c1", "shell_exec", "{\"command\":\"deploy.ps1 -Background\"}"))
                .reply(call("c2", "file_write", "{\"path\":\"a.txt\",\"content\":\"a\"}"))
                .reply(call("c3", "file_write", "{\"path\":\"b.txt\",\"content\":\"b\"}"))
                .reply(ModelReply.text("끝"));

        String taskId = mcp.ok("run_task", args("instruction", "배포하고 써줘", "client", "mac-proj", "wait_seconds", 0,
                "approve_commands", List.of("deploy.ps1 -Background"))).get("task_id").asString();
        reply(h, h.await("tool.execute"), "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\"}");
        JsonNode w1 = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(w1.get("status").asString()).isEqualTo("waiting_approval");
        assertThat(w1.get("tool_calls").get(0).get("approval").asString()).isEqualTo("approve_commands와 일치");
        assertThat(w1.get("tool_calls").get(0).get("cmd").asString()).isEqualTo("#1");
        assertThat(w1.get("approvals")).isEmpty();
        assertThat(w1.get("cursor").asString()).isEqualTo("1.0");

        CompletableFuture<JsonNode> responded = async("respond_approval", args("task_id", taskId, "approval_id",
                w1.get("pending_approval").get("approval_id").asString(), "approved", true, "since", "1.0"));
        reply(h, h.await("tool.execute"), "{\"written_bytes\":1}");
        JsonNode w2 = responded.get(15, TimeUnit.SECONDS);
        assertThat(w2.get("status").asString()).isEqualTo("waiting_approval");
        assertThat(w2.get("pending_approval").get("arguments").get("path").asString()).isEqualTo("b.txt");
        assertThat(w2.get("tool_calls")).hasSize(1);
        assertThat(w2.get("approvals")).hasSize(1);
        assertThat(w2.get("cursor").asString()).isEqualTo("2.1");
        assertThat(mcp.error("get_task", args("task_id", taskId, "since", "abc")).get("code").asString())
                .isEqualTo("INVALID_ARGUMENT");

        mcp.ok("respond_approval", args("task_id", taskId, "approval_id",
                w2.get("pending_approval").get("approval_id").asString(), "approved", true, "wait_seconds", 0));
        reply(h, h.await("tool.execute"), "{\"written_bytes\":1}");
        assertThat(mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");
    }

    @Test
    void T16_retry로_거절하면_작업이_끝나지_않고_엠마가_고쳐서_다시_요청() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(call("c1", "file_write", "{\"path\":\"a.txt\",\"content\":\"x\"}"))
                .reply(call("c2", "file_write", "{\"path\":\"a.txt\",\"content\":\"y\"}"))
                .reply(ModelReply.text("y로 썼습니다"));

        JsonNode w1 = mcp.ok("run_task", args("instruction", "a.txt 써줘", "client", "mac-proj", "wait_seconds", 30));
        String taskId = w1.get("task_id").asString();
        JsonNode w2 = mcp.ok("respond_approval", args("task_id", taskId, "approval_id",
                w1.get("pending_approval").get("approval_id").asString(), "approved", false, "retry", true,
                "reason", "x 말고 y로", "wait_seconds", 10));

        assertThat(w2.get("status").asString()).isEqualTo("waiting_approval");
        assertThat(w2.get("pending_approval").get("arguments").get("content").asString()).isEqualTo("y");
        assertThat(w2.get("approvals").get(0).get("retry").asBoolean()).isTrue();
        assertThat(w2.get("tool_calls").get(0).get("error").asString()).isEqualTo("REVISE_REQUESTED");
        assertThat(toolResults().getFirst()).contains("REVISE_REQUESTED", "x 말고 y로");

        mcp.ok("respond_approval", args("task_id", taskId, "approval_id",
                w2.get("pending_approval").get("approval_id").asString(), "approved", true, "wait_seconds", 0));
        reply(h, h.await("tool.execute"), "{\"written_bytes\":1}");
        assertThat(mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");

        assertThat(mcp.error("respond_approval", args("task_id", "t", "approval_id", "a", "approved", false,
                "retry", true)).get("message").asString()).contains("reason");
        assertThat(mcp.error("respond_approval", args("task_id", "t", "approval_id", "a", "approved", true,
                "retry", true)).get("message").asString()).contains("거절");
    }

    @Test
    void T17_shell_exec의_timeout_sec는_최대_시간까지_따르고_제어_토큰이_섞인_인자는_실행하지_않음() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(ModelReply.toolCalls(
                        new ToolCallRequest("c1", "shell_exec", "{\"command\":\"build\",\"timeout_sec\":600}"),
                        new ToolCallRequest("c2", "shell_exec", "{\"command\":\"build\",\"timeout_sec\":999999}"),
                        new ToolCallRequest("c3", "shell_exec", "{\"command\":\"Get-ChildItem <|\\\"|>\"}")))
                .reply(ModelReply.text("빌드했습니다"));

        String taskId = mcp.ok("run_task", args("instruction", "빌드", "client", "mac-proj", "wait_seconds", 0,
                "approve_commands", List.of("build"))).get("task_id").asString();
        JsonNode first = h.await("tool.execute");
        assertThat(first.get("timeout_sec").asLong()).isEqualTo(600);
        reply(h, first, "{\"exit_code\":0}");
        JsonNode second = h.await("tool.execute");
        assertThat(second.get("timeout_sec").asLong()).isEqualTo(1200);
        reply(h, second, "{\"exit_code\":0}");

        assertThat(mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");
        assertThat(toolResults().get(2)).contains("INVALID_ARGUMENTS", "제어 토큰");
        assertThat(h.poll("tool.execute", Duration.ofMillis(200))).isNull();
    }

    static String shellOut(String stdout) {
        return JSON.writeValueAsString(args("exit_code", 0, "stdout", stdout, "stderr", ""));
    }

    @Test
    void T18_commands는_모델_없이_차례로_실행하고_stop_when이_맞으면_남은_명령_없이_끝냄() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        List<String> commands = List.of("deploy.ps1 -Background", "Start-Sleep 45; deploy.ps1 -Status",
                "Start-Sleep 45; deploy.ps1 -Status", "Start-Sleep 45; deploy.ps1 -Status");

        String taskId = mcp.ok("run_task", args("client", "mac-proj", "wait_seconds", 0, "commands", commands,
                "stop_when", "^DEPLOY_DONE", "command_timeout_sec", 300)).get("task_id").asString();
        JsonNode e1 = h.await("tool.execute");
        assertThat(e1.get("arguments").asString()).contains("deploy.ps1 -Background");
        assertThat(e1.get("pre_approved").asBoolean()).isTrue();
        assertThat(e1.get("timeout_sec").asLong()).isEqualTo(300);
        reply(h, e1, shellOut("started"));
        reply(h, h.await("tool.execute"), shellOut("building...\n"));
        reply(h, h.await("tool.execute"), shellOut("x\nDEPLOY_DONE ok backup=v22\n"));

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("result").asString())
                .isEqualTo("명령 4개 중 3개 실행, 실패 0. stop_when 일치 (#3): DEPLOY_DONE ok backup=v22");
        JsonNode calls = done.get("tool_calls");
        assertThat(calls.valueStream().map(c -> c.get("cmd").asString()).toList()).containsExactly("#1", "#2", "#3");
        assertThat(calls.get(2).get("exit_code").asInt()).isZero();
        assertThat(calls.get(2).get("output").asString()).isEqualTo("x\nDEPLOY_DONE ok backup=v22");
        assertThat(calls.get(2).get("approval").asString()).isEqualTo("commands와 일치");
        assertThat(done.get("approvals")).isEmpty();
        assertThat(done.get("unexecuted_commands").valueStream().map(JsonNode::asString).toList())
                .containsExactly("#4");
        assertThat(fakeModel.invocations()).isEmpty();
        assertThat(h.poll("tool.execute", Duration.ofMillis(200))).isNull();

        // 대화에는 요청·호출·결과·서버 보고가 남아 같은 chat_id로 이어 맡길 수 있음
        JsonNode messages = mcp.ok("get_chat_history", args("chat_id", done.get("chat_id").asLong(), "limit", 20,
                "include_tools", true)).get("messages");
        assertThat(messages.get(0).get("text").asString()).startsWith("[요청자가 지정한 명령 4개를 서버가 차례로 실행했습니다");
        assertThat(messages.get(messages.size() - 1).get("text").asString()).startsWith("명령 4개 중 3개 실행");
    }

    @Test
    void T19_commands는_실패하면_멈추고_COMMAND_FAILED() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);

        String taskId = mcp.ok("run_task", args("client", "mac-proj", "wait_seconds", 0,
                "commands", List.of("build", "deploy"))).get("task_id").asString();
        reply(h, h.await("tool.execute"), JSON.writeValueAsString(args("exit_code", 1, "stdout", "compiling\n",
                "stderr", "error CS1002: ; expected\n")));

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("failed");
        assertThat(done.get("error").get("code").asString()).isEqualTo("COMMAND_FAILED");
        assertThat(done.get("error").get("message").asString()).contains("stop_on_error");
        assertThat(done.get("result").asString()).isEqualTo("명령 2개 중 1개 실행, 실패 1. #1(exit code 1)에서 멈췄습니다.");
        assertThat(done.get("tool_calls").get(0).get("stderr").asString()).isEqualTo("error CS1002: ; expected");
        assertThat(done.get("unexecuted_commands").get(0).asString()).isEqualTo("#2");
        assertThat(h.poll("tool.execute", Duration.ofMillis(200))).isNull();
        assertThat(fakeModel.invocations()).isEmpty();
    }

    @Test
    void T20_commands와_instruction을_함께_주면_명령을_다_실행한_뒤_엠마가_출력을_처리() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(ModelReply.text("Actor.GetWornItem(int)만 있습니다"));

        String taskId = mcp.ok("run_task", args("client", "mac-proj", "wait_seconds", 0,
                "commands", List.of("Select-String -Path f4se.psc -Pattern Worn"),
                "instruction", "위 출력에서 Actor의 함수 시그니처만 골라 적어")).get("task_id").asString();
        reply(h, h.await("tool.execute"), shellOut("f4se.psc:12: Form Function GetWornItem(int slot) native\n"));

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("result").asString()).isEqualTo("Actor.GetWornItem(int)만 있습니다");
        List<AgentMessage> seen = fakeModel.invocations().getFirst().history();
        assertThat(seen.getFirst().text()).startsWith("[요청자가 지정한 명령 1개를 서버가 차례로 실행했습니다")
                .endsWith("위 출력에서 Actor의 함수 시그니처만 골라 적어");
        assertThat(seen.stream().filter(m -> m.role() == Role.TOOL).findFirst().orElseThrow().result())
                .contains("GetWornItem");
        assertThat(done.has("unexecuted_commands")).isFalse();
    }

    @Test
    void T21_commands_입력_검증과_shell_exec가_없는_PC() throws Exception {
        host("ro-proj", "caller", List.of("file_read"));

        assertThat(mcp.error("run_task", args("client", "ro-proj")).get("message").asString()).contains("instruction");
        assertThat(mcp.error("run_task", args("commands", List.of("a"))).get("message").asString()).contains("client");
        assertThat(mcp.error("run_task", args("client", "ro-proj", "commands", List.of("a"),
                "approve_commands", List.of("b"))).get("message").asString()).contains("approve_commands");
        assertThat(mcp.error("run_task", args("instruction", "x", "stop_on_error", false)).get("message").asString())
                .contains("commands와 함께");
        assertThat(mcp.error("run_task", args("instruction", "x", "stop_when", "(")).get("message").asString())
                .contains("stop_when");
        assertThat(mcp.error("run_task", args("instruction", "x", "output_tail_lines", 101)).get("message").asString())
                .contains("output_tail_lines");
        assertThat(mcp.error("run_task", args("client", "ro-proj", "commands", List.of("a"), "command_timeout_sec", 0))
                .get("message").asString()).contains("command_timeout_sec");
        JsonNode noShell = mcp.error("run_task", args("client", "ro-proj", "commands", List.of("a")));
        assertThat(noShell.get("code").asString()).isEqualTo("INVALID_ARGUMENT");
        assertThat(noShell.get("message").asString()).contains("shell_exec");
        assertThat(mcp.ok("list_clients", args()).get("clients").get(0).get("busy").asBoolean()).isFalse();
    }

    @Test
    void T22_승인한_명령을_다_부르지_않고_끝내려_하면_한_번_되묻고_남은_번호를_알려줌() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(call("c1", "shell_exec", "{\"command\":\"a\"}"))
                .reply(ModelReply.text("완료"))
                .reply(call("c2", "shell_exec", "{\"command\":\"b\"}"))
                .reply(ModelReply.text("a와 b를 실행했고 c는 조건이 맞지 않아 실행하지 않았습니다"));

        String taskId = mcp.ok("run_task", args("instruction", "a, b, 필요하면 c", "client", "mac-proj",
                "wait_seconds", 0, "approve_commands", List.of("a", "b", "c"))).get("task_id").asString();
        reply(h, h.await("tool.execute"), shellOut("A"));
        reply(h, h.await("tool.execute"), shellOut("B"));

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("result").asString()).startsWith("a와 b를 실행했고");
        assertThat(done.get("unexecuted_commands").valueStream().map(JsonNode::asString).toList())
                .containsExactly("#3");
        String nudge = fakeModel.invocations().get(2).history().getLast().text();
        assertThat(nudge).startsWith("[자동 확인]").contains("- b\n- c\n");
        JsonNode messages = mcp.ok("get_chat_history", args("chat_id", done.get("chat_id").asLong(), "limit", 20))
                .get("messages");
        assertThat(messages.valueStream().map(m -> m.path("text").asString(""))).noneMatch(t -> t.contains("[자동 확인]"));
    }

    @Test
    void T23_stop_when은_모델이_부른_명령의_출력에도_적용되어_다시_묻지_않고_끝남() throws Exception {
        TestWsClient h = host("mac-proj", "caller", ALL_TOOLS);
        fakeModel.reply(call("c1", "shell_exec", "{\"command\":\"status\"}"))
                .reply(call("c2", "shell_exec", "{\"command\":\"status\"}"));

        String taskId = mcp.ok("run_task", args("instruction", "DEPLOY_DONE이 나올 때까지 status", "client", "mac-proj",
                "wait_seconds", 0, "approve_commands", List.of("status"), "stop_when", "DEPLOY_DONE",
                "output_tail_lines", 1)).get("task_id").asString();
        reply(h, h.await("tool.execute"), shellOut("building\n"));
        reply(h, h.await("tool.execute"), shellOut("step 9\nDEPLOY_DONE failed: ESP locked\n"));

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("result").asString()).isEqualTo("stop_when 일치 (#1): DEPLOY_DONE failed: ESP locked");
        assertThat(fakeModel.invocations()).hasSize(2);
        assertThat(done.get("tool_calls").get(1).get("output").asString()).isEqualTo("DEPLOY_DONE failed: ESP locked");
        assertThat(mcp.ok("get_task", args("task_id", taskId, "output_tail_lines", 0)).get("tool_calls").get(1)
                .has("output")).isFalse();
    }

    @Test
    void S4_PC가_항상_허용이라고_알린_명령은_요청자에게_묻지_않고_실행하고_사유를_남김() throws Exception {
        TestWsClient h = checkingHost("win-proj");
        fakeModel.reply(call("c1", "shell_exec", "{\"command\":\"npm test\"}")).reply(ModelReply.text("통과"));

        String taskId = mcp.ok("run_task", args("instruction", "테스트", "client", "win-proj", "wait_seconds", 0))
                .get("task_id").asString();
        checkResult(h, h.await("tool.check"), args("warnings", List.of(), "read_only", false, "always_allowed", true));
        JsonNode exec = h.await("tool.execute");
        assertThat(exec.get("pre_approved").asBoolean()).isTrue();
        reply(h, exec, "{\"exit_code\":0,\"stdout\":\"ok\",\"stderr\":\"\"}");

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("approvals")).isEmpty();
        assertThat(done.get("tool_calls").get(0).get("approval").asString()).isEqualTo("PC의 항상 허용 목록(이 폴더)");
    }

    @Test
    void S8_S9_요청자_승인을_기다리는_동안_작업_시계가_멈추고_host_registered에_기능을_알림() throws Exception {
        TestWsClient h = checkingHost("win-proj");
        JsonNode registered = h.history().stream().filter(m -> "host.registered".equals(m.get("type").asString()))
                .findFirst().orElseThrow();
        assertThat(registered.get("features").valueStream().map(JsonNode::asString)).contains("tool.approval_state");
        fakeModel.reply(call("c1", "shell_exec", "{\"command\":\"npm run build\"}")).reply(ModelReply.text("빌드"));

        String taskId = mcp.ok("run_task", args("instruction", "빌드", "client", "win-proj", "wait_seconds", 0))
                .get("task_id").asString();
        checkResult(h, h.await("tool.check"), args("warnings", List.of()));
        JsonNode waiting = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(waiting.get("status").asString()).isEqualTo("waiting_approval");
        assertThat(clocks.isPaused(McpTaskRegistry.sessionId(taskId))).isTrue();

        mcp.ok("respond_approval", args("task_id", taskId, "approval_id",
                waiting.get("pending_approval").get("approval_id").asString(), "approved", true, "wait_seconds", 0));
        JsonNode exec = h.await("tool.execute");
        assertThat(clocks.isPaused(McpTaskRegistry.sessionId(taskId))).isFalse();
        reply(h, exec, "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\"}");
        assertThat(mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");
    }

    @Test
    void S7_local_호스트가_승인을_묻는_동안에는_MCP_작업의_시계가_멈춤() throws Exception {
        TestWsClient h = host("mac-proj", "local", ALL_TOOLS);
        fakeModel.reply(call("c1", "shell_exec", "{\"command\":\"make\"}")).reply(ModelReply.text("끝"));

        String taskId = mcp.ok("run_task", args("instruction", "빌드", "client", "mac-proj", "wait_seconds", 0))
                .get("task_id").asString();
        String id = h.await("tool.execute").get("execution_id").asString();
        String owner = McpTaskRegistry.sessionId(taskId);
        h.send("{\"type\":\"tool.approval_state\",\"execution_id\":\"" + id + "\",\"asking\":true}");
        for (int i = 0; i < 100 && !clocks.isPaused(owner); i++) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertThat(clocks.isPaused(owner)).isTrue();
        h.send("{\"type\":\"tool.approval_state\",\"execution_id\":\"" + id + "\",\"asking\":false}");
        for (int i = 0; i < 100 && clocks.isPaused(owner); i++) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertThat(clocks.isPaused(owner)).isFalse();
        h.send("{\"type\":\"tool.result\",\"execution_id\":\"" + id + "\",\"result\":\"{\\\"exit_code\\\":0}\"}");
        assertThat(mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");
    }

    @Test
    void S4_셸_결과가_잘려_저장됐으면_tool_calls에_output_file() throws Exception {
        TestWsClient h = host("mac-proj", "local", ALL_TOOLS);
        fakeModel.reply(call("c1", "shell_exec", "{\"command\":\"make\"}")).reply(ModelReply.text("끝"));

        String taskId = mcp.ok("run_task", args("instruction", "빌드", "client", "mac-proj", "wait_seconds", 0))
                .get("task_id").asString();
        reply(h, h.await("tool.execute"), "{\"exit_code\":0,\"stdout\":\"…\",\"stderr\":\"\","
                + "\"output_file\":\".pa/out/20261118-140312-3f9a.log\",\"output_lines\":4210}");
        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("tool_calls").get(0).get("output_file").asString())
                .isEqualTo(".pa/out/20261118-140312-3f9a.log");
    }

    @Test
    void S3_호스트가_보낸_스킬은_list_clients에_나오고_run_task의_skill이_본문을_지시_앞에_붙임() throws Exception {
        TestWsClient c = connect();
        c.send(JSON.writeValueAsString(args("type", "host.register", "protocol", 2, "version", "0.5.0", "name", "win-proj",
                "tools", ALL_TOOLS, "workspace", args("name", "proj", "os", "win32", "shell", "powershell", "key", KEY),
                "approval", "local", "skills", List.of(args("dir", "deploy", "content",
                        "---\ndescription: 빌드해 설치\nos: windows\n---\n1. deploy.ps1 -Background\n2. -Status")))));
        c.await("host.registered");
        assertThat(mcp.ok("list_clients", args()).get("clients").get(0).get("skills").get(0).asString()).isEqualTo("deploy");

        fakeModel.reply(ModelReply.text("배포했습니다"));
        mcp.ok("run_task", args("skill", "deploy", "client", "win-proj", "wait_seconds", 10));
        String instruction = fakeModel.invocations().getFirst().history().stream().filter(m -> m.role() == Role.USER)
                .findFirst().orElseThrow().text();
        assertThat(instruction).isEqualTo("[스킬: deploy]\n1. deploy.ps1 -Background\n2. -Status\n\n[지시]\n스킬의 절차대로 진행하세요");
        assertThat(fakeModel.invocations().getFirst().systemPrompt()).contains("- deploy: 빌드해 설치 (프로젝트)");

        JsonNode missing = mcp.error("run_task", args("skill", "nope", "client", "win-proj"));
        assertThat(missing.get("message").asString()).contains("스킬이 없습니다: nope", "쓸 수 있는 스킬: deploy");
    }
}
