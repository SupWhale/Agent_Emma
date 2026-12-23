package com.personalagent.mcp.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.personalagent.mcp.dto.AutoApproveRules;
import com.personalagent.mcp.dto.McpTaskSpec;
import com.personalagent.mcp.dto.McpTaskStatus;
import com.personalagent.mcp.support.McpTaskCodec;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress.Phase;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ToolCallRequest;

import tools.jackson.databind.json.JsonMapper;

/** tool_calls의 명령·종료 코드·출력, 자동 승인 접기, 부르지 않은 명령, 끝 조건, 진행 미리보기. */
class McpTaskRecordTest {

    final List<McpTask.Snapshot> stored = new ArrayList<>();
    final McpTaskCodec codec = new McpTaskCodec(JsonMapper.builder().build());

    McpTask task(McpTaskService.RunOptions options) {
        McpTask t = new McpTask("task-0001-abcd", 1L, "작업", "pc", options, 20, OffsetDateTime::now, stored::add);
        t.start();
        return t;
    }

    McpTask approving(String... commands) {
        return task(new McpTaskService.RunOptions(AutoApproveRules.of(List.of(commands), List.of(), true), null));
    }

    Map<String, Object> view(Integer tailLines) {
        return codec.toView(codec.toHash(stored.getLast()), null, tailLines);
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> toolCalls(Integer tailLines) {
        return (List<Map<String, Object>>) view(tailLines).get("tool_calls");
    }

    static void run(McpTask t, String id, String command, String result) {
        t.accept(AgentMessage.assistant(null, List.of(new ToolCallRequest(id, "shell_exec",
                "{\"command\":\"" + command + "\"}"))));
        t.accept(AgentMessage.tool(id, "shell_exec", result));
    }

    static McpTask.ApprovalRecord auto(String reason) {
        return new McpTask.ApprovalRecord("a1", "shell_exec", true, reason, McpTask.DECIDED_BY_AUTO,
                OffsetDateTime.now());
    }

    @Test
    void 셸_명령은_번호_종료_코드_출력_끝_줄을_담고_ok는_도구_오류_여부() {
        McpTask t = approving("build", "deploy");
        run(t, "c1", "deploy", "{\"exit_code\":1,\"stdout\":\"a\\nb\\nc\\n\",\"stderr\":\"boom\"}");
        run(t, "c2", "Get-Content log.txt -Tail 2", "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\"}");

        Map<String, Object> first = toolCalls(null).getFirst();
        assertThat(first).containsEntry("ok", true).containsEntry("cmd", "#2").containsEntry("exit_code", 1)
                .containsEntry("output_chars", 10).doesNotContainKeys("output", "stderr", "stdout_tail");
        assertThat(toolCalls(2).getFirst()).containsEntry("output", "b\nc").containsEntry("stderr", "boom");
        assertThat(toolCalls(2).get(1)).containsEntry("cmd", "Get-Content log.txt -Tail 2")
                .containsEntry("output", "").doesNotContainKey("stderr");
    }

    @Test
    void 메인_루프_호출의_자동_승인은_tool_calls에_붙고_모르는_호출은_approvals에() {
        McpTask t = approving("build");
        t.accept(AgentMessage.assistant(null, List.of(new ToolCallRequest("c1", "shell_exec",
                "{\"command\":\"build\"}"))));
        t.recordAutoApproval("c1", auto("approve_commands와 일치"));
        t.accept(AgentMessage.tool("c1", "shell_exec", "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\"}"));
        t.recordAutoApproval("worker-call", auto("approve_paths와 일치: a/**"));

        Map<String, Object> v = view(null);
        assertThat(toolCalls(null).getFirst()).containsEntry("approval", "approve_commands와 일치");
        assertThat((List<?>) v.get("approvals")).hasSize(1);
        assertThat(v).containsEntry("cursor", "1.1");
    }

    @Test
    void 부르지_않은_승인_명령은_끝난_뒤에만_보이고_끝내기_전에_한_번_되물을_말이_있음() {
        McpTask t = approving("a", "b", "c");
        run(t, "c1", "a", "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\"}");

        assertThat(t.beforeFinish()).hasValueSatisfying(s -> assertThat(s).contains("- b\n- c\n", "[자동 확인]"));
        assertThat(view(null)).doesNotContainKey("unexecuted_commands");
        t.finish(McpTaskStatus.COMPLETED, "끝", null, null);
        assertThat(view(null)).containsEntry("unexecuted_commands", List.of("#2", "#3"));

        McpTask all = approving("a");
        run(all, "c1", " a ", "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\"}");
        assertThat(all.beforeFinish()).isEmpty();
    }

    @Test
    void commands_작업은_번호대로_호출을_만들고_실행하지_않은_번호를_돌려줌() {
        McpTask t = task(new McpTaskService.RunOptions(AutoApproveRules.forCommands(List.of("s", "s", "s"), List.of(),
                true), null, List.of("s", "s", "s"), true, 600, Pattern.compile("^DONE"), null, null, null, false));
        List<ToolCallRequest> calls = t.fixedCalls();
        assertThat(calls).extracting(ToolCallRequest::id).containsExactly("cmd1_task-000", "cmd2_task-000",
                "cmd3_task-000");
        assertThat(calls.getFirst().argumentsJson()).isEqualTo("{\"command\":\"s\",\"timeout_sec\":600}");
        assertThat(t.description()).isEqualTo("[명령 3개] s 외 2개\n\n작업");

        t.accept(AgentMessage.assistant(null, List.of(calls.get(0))));
        t.accept(AgentMessage.tool(calls.get(0).id(), "shell_exec", "{\"exit_code\":0,\"stdout\":\"wait\",\"stderr\":\"\"}"));
        t.accept(AgentMessage.assistant(null, List.of(calls.get(1))));
        String done = "{\"exit_code\":0,\"stdout\":\"x\\nDONE ok\\n\",\"stderr\":\"\"}";
        t.accept(AgentMessage.tool(calls.get(1).id(), "shell_exec", done));

        assertThat(t.stopAfter(calls.get(0), "{\"exit_code\":0,\"stdout\":\"wait\",\"stderr\":\"\"}")).isEmpty();
        assertThat(t.stopAfter(calls.get(1), done)).contains("stop_when 일치 (#2): DONE ok");
        assertThat(t.beforeFinish()).isEmpty();
        // 같은 명령이 여러 번 있어도 번호로 구분
        assertThat(toolCalls(null)).extracting(c -> c.get("cmd")).containsExactly("#1", "#2");
        // commands 작업은 따로 정하지 않아도 출력 끝 20줄
        assertThat(toolCalls(null).get(1)).containsEntry("output", "x\nDONE ok");
        t.finish(McpTaskStatus.COMPLETED, "끝", null, null);
        assertThat(view(null)).containsEntry("unexecuted_commands", List.of("#3"));
    }

    @Test
    void 지적은_retry_거절의_사유만_받은_순서대로_같은_말은_한_번() {
        McpTask t = approving();
        decide(t, "a1", "기존 줄은 지우지 말 것", true);
        decide(t, "a2", "그냥 거절", false);
        decide(t, "a3", "CSP는 바꾸지 말 것", true);
        decide(t, "a4", " 기존 줄은 지우지 말 것 ", true);

        assertThat(t.taskNotes()).containsExactly("기존 줄은 지우지 말 것", "CSP는 바꾸지 말 것");
    }

    @Test
    void 생각_끄기는_작업과_저장한_요청에_남고_항목이_없던_요청은_켠_것으로_읽힘() {
        McpTaskService.RunOptions off = new McpTaskService.RunOptions(AutoApproveRules.none(), null).withThinking(false);
        assertThat(task(off).thinking()).isFalse();
        assertThat(approving().thinking()).isTrue();

        String json = codec.specJson(McpTaskSpec.of("넣어", 1L, "pc", 20, off));
        assertThat(codec.spec(json).options().thinking()).isFalse();
        assertThat(codec.spec(json).options().unattendedCopy().thinking()).isFalse();
        String on = codec.specJson(McpTaskSpec.of("넣어", 1L, "pc", 20, off.withThinking(true)));
        assertThat(on).doesNotContain("\"thinking\":false");
        // 이 항목이 생기기 전에 저장한 요청(재시작 대기·예약)은 생각을 켠 것
        String old = on.replace(",\"thinking\":null", "");
        assertThat(old).doesNotContain("thinking");
        assertThat(codec.spec(old).options().thinking()).isTrue();
    }

    static void decide(McpTask t, String id, String reason, boolean retry) {
        OffsetDateTime now = OffsetDateTime.now();
        t.beginApproval(new McpTask.PendingApproval(id, "file_edit", Map.of(), false, now, now.plusMinutes(1)));
        assertThat(t.decide(id, false, reason, McpTask.DECIDED_BY_CALLER, retry)).isTrue();
    }

    @Test
    void 진행_미리보기는_실행_중에만() {
        McpTask t = approving();
        t.onModelProgress(ModelProgress.of(Phase.PROMPT));
        t.onModelProgress(new ModelProgress(Phase.REASONING, null, 21011, "…명령 3의 출력: line 1 line 2"));

        @SuppressWarnings("unchecked")
        Map<String, Object> progress = (Map<String, Object>) view(null).get("progress");
        assertThat(progress).containsEntry("phase", "reasoning").containsEntry("preview", "…명령 3의 출력: line 1 line 2");
    }
}
