package com.personalagent.mcp.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.personalagent.mcp.dto.McpTaskStatus;
import com.personalagent.mcp.support.McpTaskCodec;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress.Phase;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ToolCallRequest;

import tools.jackson.databind.json.JsonMapper;

/** MCP get_task의 progress (설계서 model-streaming-design.md 4.7, P3·P4). */
class McpTaskProgressTest {

    final List<McpTask.Snapshot> stored = new ArrayList<>();
    final McpTask task = new McpTask("t1", 1L, "작업", OffsetDateTime::now, stored::add);
    final McpTaskCodec codec = new McpTaskCodec(JsonMapper.builder().build());

    Map<String, Object> view() {
        return codec.toView(codec.toHash(stored.getLast()));
    }

    @Test
    void P3_실행_중에는_progress가_보이고_끝나면_없음() {
        task.start();
        task.onModelProgress(ModelProgress.of(Phase.PROMPT));
        task.onModelProgress(new ModelProgress(Phase.TOOL_CALL, "file_write", 8200));

        @SuppressWarnings("unchecked")
        Map<String, Object> progress = (Map<String, Object>) view().get("progress");
        assertThat(progress).containsEntry("phase", "tool_call").containsEntry("tool", "file_write")
                .containsEntry("output_chars", 8200).containsEntry("model_calls", 1).containsKey("updated_at");

        task.accept(AgentMessage.assistant(null, List.of(new ToolCallRequest("c1", "file_write", "{}"))));
        @SuppressWarnings("unchecked")
        Map<String, Object> running = (Map<String, Object>) view().get("progress");
        assertThat(running).containsEntry("phase", "tool_running").containsEntry("tool", "file_write");

        task.finish(McpTaskStatus.COMPLETED, "끝", null, null);
        assertThat(view()).doesNotContainKey("progress");
    }

    @Test
    void 단계와_한도가_progress에_보임() {
        task.start();
        task.onStep(2, 5);

        @SuppressWarnings("unchecked")
        Map<String, Object> progress = (Map<String, Object>) view().get("progress");
        assertThat(progress).containsEntry("step", 2).containsEntry("max_steps", 5);
    }

    @Test
    void cursor와_since_직전_응답_뒤에_생긴_기록만() {
        task.start();
        task.accept(AgentMessage.assistant(null, List.of(new ToolCallRequest("c1", "file_read", "{}"))));
        task.accept(AgentMessage.tool("c1", "file_read", "ok"));
        task.recordApproval(new McpTask.ApprovalRecord("a1", "shell_exec", true, "approve_commands와 일치",
                McpTask.DECIDED_BY_AUTO, OffsetDateTime.now()));
        Map<String, String> first = codec.toHash(stored.getLast());
        assertThat(codec.toView(first)).containsEntry("cursor", "1.1");

        task.accept(AgentMessage.assistant(null, List.of(new ToolCallRequest("c2", "file_edit", "{}"))));
        task.accept(AgentMessage.tool("c2", "file_edit", "{\"error\":\"EDIT_MATCH_ERROR\",\"message\":\"x\"}"));
        Map<String, String> hash = codec.toHash(stored.getLast());

        Map<String, Object> since = codec.toView(hash, "1.1");
        assertThat(since).containsEntry("cursor", "2.1");
        assertThat((List<?>) since.get("tool_calls")).hasSize(1);
        assertThat((List<?>) since.get("approvals")).isEmpty();
        assertThat((List<?>) codec.toView(hash).get("tool_calls")).hasSize(2);
        assertThat((List<?>) codec.toView(hash, "9.9").get("tool_calls")).isEmpty();
    }

    @Test
    void P4_같은_단계의_진행은_5초에_한_번만_저장() {
        task.start();
        int before = stored.size();
        task.onModelProgress(ModelProgress.of(Phase.PROMPT));
        for (int i = 1; i <= 50; i++) {
            task.onModelProgress(new ModelProgress(Phase.TEXT, null, i));
        }
        // PROMPT, TEXT로 바뀔 때 각 1번
        assertThat(stored.size() - before).isEqualTo(2);
    }
}
