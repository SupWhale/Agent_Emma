package com.personalagent.mcp;

import static com.personalagent.mcp.McpTestClient.args;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.service.ChatService;
import com.personalagent.config.AgentProperties;
import com.personalagent.mcp.dto.McpTaskSpec;
import com.personalagent.mcp.service.McpTaskService;
import com.personalagent.mcp.support.McpTaskCodec;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.redis.repository.McpTaskRepository;
import com.personalagent.redis.support.RedisKeys;

import tools.jackson.databind.JsonNode;

/** MCP 작업 재시작·중복 방지·도구 집합 (loop-control-design.md 3장·5장, Q1·Q2·T1). */
class McpLoopControlIntegrationTest extends IntegrationTestSupport {

    @LocalServerPort
    int port;
    @Autowired
    McpTaskService taskService;
    @Autowired
    McpTaskRepository repository;
    @Autowired
    McpTaskCodec codec;
    @Autowired
    ChatService chatService;
    @Autowired
    AgentProperties props;

    McpTestClient mcp;

    @BeforeEach
    void client() {
        mcp = new McpTestClient(port, McpServerIntegrationTest.TOKEN);
    }

    @Test
    void Q1_서버_시작_때_대기_목록의_queued_작업을_원래_요청대로_실행하고_실행_중이던_작업은_이어_하지_않음() throws Exception {
        Long chatId = chatService.create(props.auth().userId(), ClientInfo.MCP, null, null).getPid();
        McpTaskSpec spec = new McpTaskSpec("재시작 전에 맡긴 일", chatId, null, 5, List.of(), List.of(), true,
                null, List.of(), true, null, null, null, List.of("file_read"), null, false, null);
        storeQueued("queued-task", "queued", spec);
        storeQueued("running-task", "running", spec);
        fakeModel.reply(ModelReply.text("이어서 끝냄"));

        taskService.resumeQueued();

        JsonNode done = mcp.ok("get_task", args("task_id", "queued-task", "wait_seconds", 10));
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("result").asString()).isEqualTo("이어서 끝냄");
        assertThat(done.get("chat_id").asLong()).isEqualTo(chatId);
        assertThat(fakeModel.invocations().getFirst().history().getLast().text()).isEqualTo("재시작 전에 맡긴 일");
        assertThat(fakeModel.invocations().getFirst().tools()).extracting(d -> d.name()).containsExactly("file_read");
        JsonNode interrupted = mcp.ok("get_task", args("task_id", "running-task", "wait_seconds", 0));
        assertThat(interrupted.get("error").get("code").asString()).isEqualTo("INTERRUPTED");
        assertThat(fakeModel.invocations()).hasSize(1);
        assertThat(repository.queued()).isEmpty();
    }

    @Test
    void Q2_같은_idempotency_key면_같은_작업을_돌려주고_형식이_틀리면_INVALID_ARGUMENT() throws Exception {
        fakeModel.reply(ModelReply.text("한 번만 실행"));

        JsonNode first = mcp.ok("run_task", args("instruction", "배포", "idempotency_key", "deploy:2026-11-18.1",
                "wait_seconds", 10));
        JsonNode again = mcp.ok("run_task", args("instruction", "배포", "idempotency_key", "deploy:2026-11-18.1",
                "wait_seconds", 10));

        assertThat(again.get("task_id").asString()).isEqualTo(first.get("task_id").asString());
        assertThat(again.get("result").asString()).isEqualTo("한 번만 실행");
        assertThat(fakeModel.invocations()).hasSize(1);
        assertThat(redis.getExpire(RedisKeys.mcpTaskKey("deploy:2026-11-18.1"))).isPositive();
        assertThat(mcp.error("run_task", args("instruction", "x", "idempotency_key", "공백 있는 키")).get("code")
                .asString()).isEqualTo("INVALID_ARGUMENT");
    }

    @Test
    void T1_run_task의_tools로_고른_도구만_보이고_맞지_않는_항목은_INVALID_ARGUMENT() throws Exception {
        fakeModel.reply(ModelReply.text("읽기만 했습니다"));

        mcp.ok("run_task", args("instruction", "살펴봐", "tools", List.of("read-only"), "wait_seconds", 10));

        assertThat(fakeModel.invocations().getFirst().tools()).extracting(d -> d.name())
                .contains("file_read", "file_list").doesNotContain("file_write", "file_edit", "worker_file");
        JsonNode error = mcp.error("run_task", args("instruction", "x", "tools", List.of("file_read", "nope")));
        assertThat(error.get("code").asString()).isEqualTo("INVALID_ARGUMENT");
        assertThat(error.get("message").asString()).contains("'nope'", "read-only", "code");
        assertThat(fakeModel.invocations()).hasSize(1);
    }

    /** 재시작 전 run_task가 남긴 것처럼 작업 상태·요청 JSON·대기 목록을 넣는다. */
    private void storeQueued(String taskId, String status, McpTaskSpec spec) {
        redis.opsForHash().putAll(RedisKeys.mcpTask(taskId), Map.ofEntries(
                Map.entry("task_id", taskId), Map.entry("status", status),
                Map.entry("chat_id", String.valueOf(spec.chatId())), Map.entry("instruction", spec.instruction()),
                Map.entry("created_dt", "2026-11-18T10:00+09:00"), Map.entry("started_dt", ""),
                Map.entry("finished_dt", ""), Map.entry("result", ""), Map.entry("error_code", ""),
                Map.entry("error_message", ""), Map.entry("tool_calls", "[]"), Map.entry("pending_approval", ""),
                Map.entry("approvals", "[]")));
        repository.saveSpec(taskId, codec.specJson(spec), java.time.Duration.ofHours(1));
        repository.pushQueued(taskId);
    }
}
