package com.personalagent.mcp;

import static com.personalagent.mcp.McpTestClient.args;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.repository.ChatRepository;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.redis.support.RedisKeys;
import com.personalagent.tool.support.ToolErrors;
import com.personalagent.ws.TestWsClient;

import tools.jackson.databind.JsonNode;

/** MCP 서버 (설계서 7.3 C1~C16). */
public class McpServerIntegrationTest extends IntegrationTestSupport {

    public static final String TOKEN = "mcp-test-token";

    @LocalServerPort
    int port;
    @Autowired
    ChatRepository chatRepository;
    @Autowired
    com.personalagent.config.AgentProperties props;

    McpTestClient mcp;

    @BeforeEach
    void client() {
        mcp = new McpTestClient(port, TOKEN);
    }

    @Test
    void C1_토큰_Origin_검사() throws Exception {
        String init = mcp.body("initialize", args("protocolVersion", "2025-06-18", "capabilities", Map.of(),
                "clientInfo", args("name", "t", "version", "1")));

        HttpResponse<String> none = mcp.post(mcp.uri(), init);
        assertThat(none.statusCode()).isEqualTo(401);
        assertThat(none.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        assertThat(mcp.post(mcp.uri(), init, "Authorization", "Bearer wrong").statusCode()).isEqualTo(401);
        // 쿼리 파라미터 토큰은 받지 않음
        assertThat(mcp.post(URI.create(mcp.uri() + "?token=" + TOKEN), init).statusCode()).isEqualTo(401);
        // 허용되지 않은 Origin은 토큰이 맞아도 403
        assertThat(mcp.post(mcp.uri(), init, "Authorization", "Bearer " + TOKEN, "Origin", "http://evil.example")
                .statusCode()).isEqualTo(403);
        assertThat(mcp.post(mcp.uri(), init, "Authorization", "Bearer " + TOKEN, "Origin", "http://allowed.example")
                .statusCode()).isEqualTo(200);

        JsonNode result = mcp.initialize();
        assertThat(result.get("serverInfo").get("name").asString()).isEqualTo("personal-agent");
        assertThat(result.get("capabilities").has("tools")).isTrue();
        assertThat(result.get("instructions").asString()).contains("respond_approval");
    }

    @Test
    void C2_도구_7종과_스키마_힌트() throws Exception {
        JsonNode tools = mcp.request("tools/list", Map.of()).get("tools");
        assertThat(tools.valueStream().map(t -> t.get("name").asString()).toList()).containsExactlyInAnyOrder(
                "run_task", "get_task", "respond_approval", "cancel_task", "list_chats", "get_chat_history",
                "list_clients", "schedule_task", "list_schedules", "delete_schedule");

        JsonNode run = tool(tools, "run_task");
        // instruction 또는 commands 중 하나가 필요하므로 스키마에서는 둘 다 선택
        assertThat(run.get("inputSchema").path("required").valueStream().map(JsonNode::asString).toList()).isEmpty();
        assertThat(run.get("inputSchema").get("properties").propertyNames())
                .containsExactlyInAnyOrder("instruction", "chat_id", "wait_seconds", "client", "max_steps",
                        "approve_commands", "approve_paths", "approve_read_only", "commands", "stop_on_error",
                        "command_timeout_sec", "stop_when", "output_tail_lines", "skill", "tools", "idempotency_key", "server",
                        "thinking");
        assertThat(run.get("inputSchema").get("properties").get("commands").get("type").asString()).isEqualTo("array");
        assertThat(run.get("inputSchema").get("properties").get("approve_commands").get("type").asString())
                .isEqualTo("array");
        assertThat(run.get("annotations").get("destructiveHint").asBoolean()).isTrue();
        assertThat(tool(tools, "respond_approval").get("annotations").get("destructiveHint").asBoolean()).isTrue();
        assertThat(tool(tools, "respond_approval").get("inputSchema").get("required").valueStream()
                .map(JsonNode::asString).toList()).containsExactlyInAnyOrder("task_id", "approval_id", "approved");
        assertThat(tool(tools, "respond_approval").get("inputSchema").get("properties").propertyNames())
                .contains("retry", "wait_seconds", "since", "output_tail_lines");
        assertThat(tool(tools, "get_task").get("inputSchema").get("properties").propertyNames())
                .contains("since", "output_tail_lines");
        assertThat(tool(tools, "get_task").get("annotations").get("readOnlyHint").asBoolean()).isTrue();
        assertThat(tool(tools, "get_chat_history").get("inputSchema").get("properties").propertyNames())
                .containsExactlyInAnyOrder("chat_id", "limit", "include_tools", "max_result_chars");
    }

    @Test
    void C3_run_task_즉시_완료_새_mcp_대화() throws Exception {
        fakeModel.reply(ModelReply.text("작업 결과입니다"));

        JsonNode r = mcp.ok("run_task", args("instruction", "README를 요약해줘", "wait_seconds", 10));

        assertThat(r.get("status").asString()).isEqualTo("completed");
        assertThat(r.get("result").asString()).isEqualTo("작업 결과입니다");
        assertThat(r.get("task_id").asString()).isNotBlank();
        assertThat(r.get("tool_calls").isEmpty()).isTrue();
        assertThat(r.has("error")).isFalse();
        assertThat(r.has("pending_approval")).isFalse();
        assertThat(r.get("created_at").asString()).endsWith("+09:00");
        long chatId = r.get("chat_id").asLong();
        assertThat(chatRepository.findById(chatId)).hasValueSatisfying(chat -> {
            assertThat(chat.getClientType()).isEqualTo("mcp");
            assertThat(chat.getTitle()).isEqualTo("README를 요약해줘");
        });
        // MCP 작업 시스템 프롬프트를 사용
        assertThat(fakeModel.invocations().get(0).systemPrompt()).contains("다른 AI 에이전트");
    }

    @Test
    void C4_wait_0이면_진행_상태와_task_id_get_task로_결과() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        fakeModel.reply(() -> {
            await(release);
            return ModelReply.text("늦은 답");
        });

        JsonNode started = mcp.ok("run_task", args("instruction", "느린 작업", "wait_seconds", 0));
        assertThat(started.get("status").asString()).isIn("queued", "running");
        assertThat(started.has("result")).isFalse();

        release.countDown();
        JsonNode done = mcp.ok("get_task", args("task_id", started.get("task_id").asString(), "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("result").asString()).isEqualTo("늦은 답");
        assertThat(done.has("started_at")).isTrue();
        assertThat(done.has("finished_at")).isTrue();
    }

    @Test
    void C5_자동_허용_도구는_승인_없이_실행되고_auto로_기록() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_auto", "{\"x\":1}")))
                .reply(ModelReply.text("결과를 보고합니다"));

        JsonNode r = mcp.ok("run_task", args("instruction", "자동 허용 도구 실행", "wait_seconds", 10));

        assertThat(r.get("status").asString()).isEqualTo("completed");
        assertThat(fakeTool("fake_auto").calls()).hasSize(1);
        assertThat(names(r.get("tool_calls"))).containsExactly("fake_auto");
        assertThat(r.get("tool_calls").get(0).get("ok").asBoolean()).isTrue();
        // 메인 루프의 자동 승인은 approvals 대신 tool_calls의 approval로
        assertThat(r.get("tool_calls").get(0).get("approval").asString()).isEqualTo("auto-approve-tools(서버 설정)");
        assertThat(r.get("approvals")).isEmpty();
    }

    @Test
    void C6_실행_중_취소하면_cancelled_중단된_도구_호출은_다음_요청에서_오류로_보임() throws Exception {
        fakeTool("fake_tool").sleeping(Duration.ofSeconds(10));
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_tool", "{}")));
        JsonNode started = mcp.ok("run_task", args("instruction", "오래 걸리는 작업", "wait_seconds", 0));
        String taskId = started.get("task_id").asString();
        long chatId = started.get("chat_id").asLong();
        poll(() -> !fakeTool("fake_tool").calls().isEmpty());

        JsonNode cancelled = mcp.ok("cancel_task", args("task_id", taskId));
        assertThat(cancelled.get("status").asString()).isEqualTo("cancelled");
        assertThat(mcp.ok("cancel_task", args("task_id", taskId)).get("status").asString()).isEqualTo("cancelled");

        fakeTool("fake_tool").reset();
        fakeModel.reply(ModelReply.text("이어서 답합니다"));
        JsonNode next = mcp.ok("run_task", args("instruction", "다시 해줘", "chat_id", chatId, "wait_seconds", 10));
        assertThat(next.get("status").asString()).isEqualTo("completed");
        assertThat(fakeModel.invocations()).hasSize(2);
        AgentMessage stopped = fakeModel.invocations().get(1).history().stream()
                .filter(m -> m.role() == Role.TOOL && "c1".equals(m.toolCallId())).findFirst().orElseThrow();
        assertThat(ToolErrors.codeOf(stopped.result())).contains("INTERRUPTED");
    }

    @Test
    void C7_chat_id로_이어가면_이전_이력이_모델에_전달() throws Exception {
        fakeModel.reply(ModelReply.text("첫 답")).reply(ModelReply.text("둘째 답"));

        long chatId = mcp.ok("run_task", args("instruction", "첫 질문", "wait_seconds", 10)).get("chat_id").asLong();
        JsonNode second = mcp.ok("run_task", args("instruction", "둘째 질문", "chat_id", chatId, "wait_seconds", 10));

        assertThat(second.get("chat_id").asLong()).isEqualTo(chatId);
        assertThat(second.get("result").asString()).isEqualTo("둘째 답");
        assertThat(fakeModel.invocations().get(1).history()).extracting(AgentMessage::text)
                .containsSubsequence("첫 질문", "첫 답", "둘째 질문");
        assertThat(mcp.error("run_task", args("instruction", "x", "chat_id", 999999)).get("code").asString())
                .isEqualTo("CHAT_NOT_FOUND");
    }

    @Test
    void C8_같은_대화를_처리_중이면_BUSY_웹과_잠금_공유() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        fakeModel.reply(() -> {
            await(release);
            return ModelReply.text("느린 답");
        });
        JsonNode started = mcp.ok("run_task", args("instruction", "느린 작업", "wait_seconds", 0));
        long chatId = started.get("chat_id").asLong();

        JsonNode busy = mcp.error("run_task", args("instruction", "끼어들기", "chat_id", chatId, "wait_seconds", 0));
        assertThat(busy.get("code").asString()).isEqualTo("BUSY");
        try (TestWsClient web = TestWsClient.connect(port, "test-token")) {
            web.send("{\"type\":\"session.start\",\"chat_id\":" + chatId + "}");
            web.await("session.started");
            web.send("{\"type\":\"chat.send\",\"text\":\"웹에서 끼어들기\"}");
            assertThat(web.await("error").get("code").asString()).isEqualTo("BUSY");
        }
        JsonNode listed = mcp.ok("list_chats", args("client_type", "mcp"));
        JsonNode item = listed.get("items").valueStream()
                .filter(i -> i.get("chat_id").asLong() == chatId).findFirst().orElseThrow();
        assertThat(item.get("running").asBoolean()).isTrue();
        assertThat(item.get("client_type").asString()).isEqualTo("mcp");

        release.countDown();
        JsonNode done = mcp.ok("get_task", args("task_id", started.get("task_id").asString(), "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
    }

    @Test
    void C9_대기열이_가득_차면_BUSY_대기_중_취소는_바로_cancelled() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        fakeModel.reply(() -> {
            await(release);
            return ModelReply.text("첫 작업 답");
        }).reply(ModelReply.text("둘째 작업 답"));
        String first = mcp.ok("run_task", args("instruction", "작업1", "wait_seconds", 0)).get("task_id").asString();
        poll(() -> fakeModel.invocations().size() == 1);

        JsonNode second = mcp.ok("run_task", args("instruction", "작업2", "wait_seconds", 0));
        JsonNode third = mcp.ok("run_task", args("instruction", "작업3", "wait_seconds", 0));
        assertThat(second.get("status").asString()).isEqualTo("queued");
        JsonNode busy = mcp.error("run_task", args("instruction", "작업4", "wait_seconds", 0));
        assertThat(busy.get("code").asString()).isEqualTo("BUSY");
        assertThat(busy.get("message").asString()).contains("대기 중인 작업이 너무 많습니다");

        JsonNode cancelled = mcp.ok("cancel_task", args("task_id", third.get("task_id").asString()));
        assertThat(cancelled.get("status").asString()).isEqualTo("cancelled");

        release.countDown();
        assertThat(mcp.ok("get_task", args("task_id", first, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");
        JsonNode secondDone = mcp.ok("get_task", args("task_id", second.get("task_id").asString(), "wait_seconds", 10));
        assertThat(secondDone.get("result").asString()).isEqualTo("둘째 작업 답");
        assertThat(fakeModel.invocations()).hasSize(2);   // 취소된 작업은 실행되지 않음
    }

    @Test
    void C10_메모리에_없는_running_작업은_INTERRUPTED로_바뀜() throws Exception {
        String taskId = "orphan-task";
        redis.opsForHash().putAll(RedisKeys.mcpTask(taskId), Map.ofEntries(
                Map.entry("task_id", taskId), Map.entry("status", "running"), Map.entry("chat_id", "1"),
                Map.entry("instruction", "x"), Map.entry("created_dt", "2026-10-13T10:00+09:00"),
                Map.entry("started_dt", ""), Map.entry("finished_dt", ""), Map.entry("result", ""),
                Map.entry("error_code", ""), Map.entry("error_message", ""), Map.entry("tool_calls", "[]"),
                Map.entry("pending_approval", ""), Map.entry("approvals", "[]")));

        JsonNode r = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 0));

        assertThat(r.get("status").asString()).isEqualTo("failed");
        assertThat(r.get("error").get("code").asString()).isEqualTo("INTERRUPTED");
        assertThat(redis.opsForHash().get(RedisKeys.mcpTask(taskId), "status")).isEqualTo("failed");
        assertThat(redis.getExpire(RedisKeys.mcpTask(taskId))).isPositive();
        assertThat(mcp.error("get_task", args("task_id", "no-such-task")).get("code").asString())
                .isEqualTo("TASK_NOT_FOUND");
    }

    @Test
    void C11_호출자_승인_후_실행되고_approvals에_기록() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_danger", "{\"path\":\"calc.py\",\"x\":1}")))
                .reply(ModelReply.text("변경 결과를 보고합니다"));

        long t0 = System.nanoTime();
        JsonNode waiting = mcp.ok("run_task", args("instruction", "calc.py 고쳐줘", "wait_seconds", 30));
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
        assertThat(waiting.get("status").asString()).isEqualTo("waiting_approval");
        JsonNode pending = waiting.get("pending_approval");
        assertThat(pending.get("tool_name").asString()).isEqualTo("fake_danger");
        assertThat(pending.get("arguments").get("path").asString()).isEqualTo("calc.py");
        assertThat(pending.get("arguments_truncated").asBoolean()).isFalse();
        assertThat(pending.get("expires_at").asString()).isNotBlank();
        assertThat(fakeTool("fake_danger").calls()).isEmpty();
        String taskId = waiting.get("task_id").asString();

        JsonNode responded = mcp.ok("respond_approval", args("task_id", taskId,
                "approval_id", pending.get("approval_id").asString(), "approved", true));
        assertThat(responded.get("status").asString()).isIn("running", "completed");
        assertThat(responded.has("pending_approval")).isFalse();
        assertThat(responded.get("approvals").get(0).get("decided_by").asString()).isEqualTo("caller");

        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(fakeTool("fake_danger").calls()).hasSize(1);
        assertThat(done.get("tool_calls").get(0).get("ok").asBoolean()).isTrue();
        JsonNode approval = done.get("approvals").get(0);
        assertThat(approval.get("approved").asBoolean()).isTrue();
        assertThat(approval.get("tool_name").asString()).isEqualTo("fake_danger");
    }

    @Test
    void C12_거절_사유가_엠마에게_전달되고_도구는_실행되지_않음() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_danger", "{\"path\":\"README.md\"}")))
                .reply(ModelReply.text("요청자가 거절해 진행하지 않았습니다"));
        JsonNode waiting = mcp.ok("run_task", args("instruction", "README 덮어써줘", "wait_seconds", 30));
        String taskId = waiting.get("task_id").asString();

        mcp.ok("respond_approval", args("task_id", taskId, "approval_id",
                waiting.get("pending_approval").get("approval_id").asString(), "approved", false,
                "reason", "README 전체를 덮어쓰지 말 것"));
        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));

        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(fakeTool("fake_danger").calls()).isEmpty();
        assertThat(done.get("tool_calls").get(0).get("error").asString()).isEqualTo("REJECTED");
        JsonNode approval = done.get("approvals").get(0);
        assertThat(approval.get("approved").asBoolean()).isFalse();
        assertThat(approval.get("reason").asString()).isEqualTo("README 전체를 덮어쓰지 말 것");
        assertThat(approval.get("decided_by").asString()).isEqualTo("caller");
        AgentMessage rejected = fakeModel.invocations().get(1).history().stream()
                .filter(m -> m.role() == Role.TOOL).findFirst().orElseThrow();
        assertThat(rejected.result()).contains("REJECTED", "README 전체를 덮어쓰지 말 것", "실행되지 않았습니다");
    }

    @Test
    void C13_승인_대기_시간이_지나면_거절되고_timeout으로_기록() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_danger", "{}")))
                .reply(ModelReply.text("승인을 받지 못해 진행하지 않았습니다"));
        JsonNode waiting = mcp.ok("run_task", args("instruction", "위험 작업", "wait_seconds", 30));
        String taskId = waiting.get("task_id").asString();
        assertThat(waiting.get("status").asString()).isEqualTo("waiting_approval");

        poll(() -> status(taskId).equals("completed"));   // agent.mcp.approval-timeout: 2s (테스트)
        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 0));
        assertThat(fakeTool("fake_danger").calls()).isEmpty();
        assertThat(done.get("tool_calls").get(0).get("error").asString()).isEqualTo("REJECTED");
        JsonNode approval = done.get("approvals").get(0);
        assertThat(approval.get("approved").asBoolean()).isFalse();
        assertThat(approval.get("decided_by").asString()).isEqualTo("timeout");
    }

    @Test
    void C14_승인_대기_중_취소하면_cancelled_도구는_실행되지_않음() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_danger", "{}")));
        JsonNode waiting = mcp.ok("run_task", args("instruction", "위험 작업", "wait_seconds", 30));
        String taskId = waiting.get("task_id").asString();
        String approvalId = waiting.get("pending_approval").get("approval_id").asString();

        JsonNode cancelled = mcp.ok("cancel_task", args("task_id", taskId));

        assertThat(cancelled.get("status").asString()).isEqualTo("cancelled");
        assertThat(cancelled.has("pending_approval")).isFalse();
        assertThat(mcp.error("respond_approval", args("task_id", taskId, "approval_id", approvalId, "approved", true))
                .get("code").asString()).isEqualTo("APPROVAL_NOT_FOUND");
        Thread.sleep(200);
        assertThat(fakeTool("fake_danger").calls()).isEmpty();
        assertThat(fakeModel.invocations()).hasSize(1);
    }

    @Test
    void C15_다른_승인_id_없는_작업_이미_처리된_승인은_오류이고_대기_중인_승인은_그대로() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_danger", "{}")))
                .reply(ModelReply.text("결과를 보고합니다"));
        JsonNode waiting = mcp.ok("run_task", args("instruction", "위험 작업", "wait_seconds", 30));
        String taskId = waiting.get("task_id").asString();
        String approvalId = waiting.get("pending_approval").get("approval_id").asString();

        assertThat(mcp.error("respond_approval", args("task_id", taskId, "approval_id", "other-approval", "approved", true))
                .get("code").asString()).isEqualTo("APPROVAL_NOT_FOUND");
        assertThat(mcp.error("respond_approval", args("task_id", "no-such-task", "approval_id", approvalId,
                "approved", true)).get("code").asString()).isEqualTo("TASK_NOT_FOUND");
        JsonNode still = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 0));
        assertThat(still.get("status").asString()).isEqualTo("waiting_approval");
        assertThat(still.get("pending_approval").get("approval_id").asString()).isEqualTo(approvalId);

        mcp.ok("respond_approval", args("task_id", taskId, "approval_id", approvalId, "approved", true));
        assertThat(mcp.error("respond_approval", args("task_id", taskId, "approval_id", approvalId, "approved", false))
                .get("code").asString()).isEqualTo("APPROVAL_NOT_FOUND");
        JsonNode done = mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("approvals")).hasSize(1);
        assertThat(fakeTool("fake_danger").calls()).hasSize(1);
    }

    @Test
    void C16_상세_이력은_도구_인자와_잘린_결과를_포함_기본은_텍스트만() throws Exception {
        fakeTool("fake_tool").behavior(a -> "결과".repeat(100));
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_tool", "{\"path\":\"a.txt\"}")))
                .reply(ModelReply.text("읽은 내용을 요약했습니다"));
        long chatId = mcp.ok("run_task", args("instruction", "a.txt 읽어줘", "wait_seconds", 10)).get("chat_id").asLong();

        JsonNode basic = mcp.ok("get_chat_history", args("chat_id", chatId));
        assertThat(basic.get("messages").valueStream().map(m -> m.get("role").asString()).toList())
                .containsExactly("user", "assistant");

        JsonNode full = mcp.ok("get_chat_history", args("chat_id", chatId, "include_tools", true,
                "max_result_chars", 100));
        JsonNode msgs = full.get("messages");
        assertThat(msgs.valueStream().map(m -> m.get("role").asString()).toList())
                .containsExactly("user", "assistant", "tool", "assistant");
        JsonNode call = msgs.get(1).get("tool_calls").get(0);
        assertThat(call.get("name").asString()).isEqualTo("fake_tool");
        assertThat(call.get("arguments").asString()).contains("a.txt");
        assertThat(msgs.get(1).get("text").isNull()).isTrue();
        JsonNode tool = msgs.get(2);
        assertThat(tool.get("tool_call_id").asString()).isEqualTo("c1");
        assertThat(tool.get("result").asString()).hasSize(100);
        assertThat(tool.get("result_chars").asInt()).isEqualTo(200);
        assertThat(tool.get("result_truncated").asBoolean()).isTrue();
        assertThat(mcp.error("get_chat_history", args("chat_id", 999999)).get("code").asString())
                .isEqualTo("CHAT_NOT_FOUND");
    }

    @Test
    void 입력_오류는_INVALID_ARGUMENT() throws Exception {
        assertThat(mcp.error("run_task", args("instruction", "  ")).get("code").asString()).isEqualTo("INVALID_ARGUMENT");
        assertThat(mcp.error("run_task", args("instruction", "x".repeat(20_001))).get("code").asString())
                .isEqualTo("INVALID_ARGUMENT");
        assertThat(mcp.error("run_task", args("instruction", "x", "wait_seconds", -1)).get("code").asString())
                .isEqualTo("INVALID_ARGUMENT");
        assertThat(mcp.error("list_chats", args("client_type", "desktop")).get("code").asString())
                .isEqualTo("INVALID_ARGUMENT");
        assertThat(mcp.error("respond_approval", args("task_id", "t", "approval_id", "a", "approved", true,
                "reason", "x".repeat(501))).get("code").asString()).isEqualTo("INVALID_ARGUMENT");
        assertThat(fakeModel.invocations()).isEmpty();
    }

    @Test
    void C17_반복_한도에_닿으면_LOOP_LIMIT이고_result에_엠마가_정리한_한_일과_남은_일() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_read", "{\"path\":\"a.txt\"}")))
                .reply(ModelReply.toolCalls(new ToolCallRequest("c2", "file_read", "{\"path\":\"b.txt\"}")))
                .reply(ModelReply.text("a, b를 확인했고 c가 남았습니다"));

        JsonNode done = mcp.ok("run_task", args("instruction", "세 파일 확인해줘", "max_steps", 2, "wait_seconds", 10));

        assertThat(done.get("status").asString()).isEqualTo("failed");
        assertThat(done.get("error").get("code").asString()).isEqualTo("LOOP_LIMIT");
        assertThat(done.get("error").get("message").asString()).contains("반복 한도(2단계)", "max_steps");
        assertThat(done.get("result").asString()).isEqualTo("a, b를 확인했고 c가 남았습니다");
        assertThat(done.get("tool_calls")).hasSize(2);
        assertThat(mcp.error("run_task", args("instruction", "x", "max_steps", 0)).get("code").asString())
                .isEqualTo("INVALID_ARGUMENT");
        assertThat(mcp.error("run_task", args("instruction", "x", "max_steps", 51)).get("message").asString())
                .contains("1~50");
        assertThat(mcp.error("run_task", args("instruction", "x", "approve_paths", List.of("../secret")))
                .get("message").asString()).contains("approve_paths");
    }

    @Test
    void C18_서버_작업_공간의_file_edit는_승인_전에_확인하고_diff를_보여줌() throws Exception {
        java.nio.file.Path ws = java.nio.file.Path.of(props.tools().workspaceRoot());
        java.nio.file.Files.createDirectories(ws);
        java.nio.file.Path file = ws.resolve("c18.py");
        java.nio.file.Files.writeString(file, "x = 1\ny = 2\n");
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "file_edit",
                        "{\"path\":\"c18.py\",\"old_str\":\"zzz\",\"new_str\":\"q\"}")))
                .reply(ModelReply.toolCalls(new ToolCallRequest("c2", "file_edit",
                        "{\"path\":\"c18.py\",\"old_str\":\"y = 2\",\"new_str\":\"y = 3\"}")))
                .reply(ModelReply.text("고쳤습니다"));

        JsonNode waiting = mcp.ok("run_task", args("instruction", "c18.py 고쳐줘", "wait_seconds", 30));

        assertThat(waiting.get("status").asString()).isEqualTo("waiting_approval");
        assertThat(waiting.get("tool_calls").get(0).get("error").asString()).isEqualTo("EDIT_MATCH_ERROR");
        assertThat(waiting.get("approvals")).isEmpty();
        JsonNode pending = waiting.get("pending_approval");
        assertThat(pending.get("diff").asString())
                .isEqualTo("--- a/c18.py\n+++ b/c18.py\n@@ -1,2 +1,2 @@\n x = 1\n-y = 2\n+y = 3\n");
        assertThat(pending.get("arguments").propertyNames()).containsExactly("path");

        JsonNode done = mcp.ok("respond_approval", args("task_id", waiting.get("task_id").asString(), "approval_id",
                pending.get("approval_id").asString(), "approved", true, "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(java.nio.file.Files.readString(file)).isEqualTo("x = 1\ny = 3\n");
    }

    String status(String taskId) {
        try {
            return mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 0)).get("status").asString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static void poll(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("10초 안에 조건을 만족하지 않았습니다");
            }
            Thread.sleep(20);
        }
    }

    static JsonNode tool(JsonNode tools, String name) {
        return tools.valueStream().filter(t -> t.get("name").asString().equals(name)).findFirst().orElseThrow();
    }

    static List<String> names(JsonNode array) {
        return array.valueStream().map(n -> n.get("name").asString()).toList();
    }

    @Test
    void S2_ssh_exec_위험_경고는_pending_approval에_붙고_금지_명령은_묻지_않고_BLOCKED() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "ssh_exec",
                        "{\"host\":\"home-server\",\"command\":\"git -C /srv/app reset --hard\"}")))
                .reply(ModelReply.text("거절되었습니다"));
        JsonNode waiting = mcp.ok("run_task", args("instruction", "되돌려", "wait_seconds", 30));
        assertThat(waiting.get("status").asString()).isEqualTo("waiting_approval");
        assertThat(waiting.get("pending_approval").get("warnings").get(0).asString())
                .isEqualTo("git reset --hard: 커밋하지 않은 변경을 버립니다");
        String taskId = waiting.get("task_id").asString();
        mcp.ok("respond_approval", args("task_id", taskId, "approval_id",
                waiting.get("pending_approval").get("approval_id").asString(), "approved", false));
        assertThat(mcp.ok("get_task", args("task_id", taskId, "wait_seconds", 10)).get("status").asString())
                .isEqualTo("completed");

        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c2", "ssh_exec",
                        "{\"host\":\"home-server\",\"command\":\"sudo mkfs.ext4 /dev/sdb1\"}")))
                .reply(ModelReply.text("실행하지 않는 명령입니다"));
        JsonNode blocked = mcp.ok("run_task", args("instruction", "포맷", "wait_seconds", 30));
        assertThat(blocked.get("status").asString()).isEqualTo("completed");
        assertThat(blocked.get("approvals")).isEmpty();
        assertThat(blocked.get("tool_calls").get(0).get("error").asString()).isEqualTo("BLOCKED");
    }
}
