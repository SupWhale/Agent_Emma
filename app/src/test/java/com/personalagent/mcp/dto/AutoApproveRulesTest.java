package com.personalagent.mcp.dto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.personalagent.common.exception.AgentException;
import com.personalagent.tool.dto.ToolPreview;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** run_task의 approve_commands·approve_paths·approve_read_only. */
class AutoApproveRulesTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final ToolPreview READ_ONLY = new ToolPreview(null, false, List.of(), true);

    static JsonNode args(String json) {
        return JSON.readTree(json);
    }

    @Test
    void 명령은_글자_그대로_같을_때만_앞뒤_공백은_무시() {
        AutoApproveRules r = AutoApproveRules.of(List.of(" tools\\build\\deploy.ps1 -Status "), null, false);

        assertThat(r.match("shell_exec", args("{\"command\":\"tools\\\\build\\\\deploy.ps1 -Status\"}"), null, false, true))
                .hasValue("approve_commands와 일치");
        assertThat(r.match("ssh_exec", args("{\"host\":\"h\",\"command\":\"tools\\\\build\\\\deploy.ps1 -Status\"}"),
                null, false, true)).isPresent();
        assertThat(r.match("shell_exec", args("{\"command\":\"tools\\\\build\\\\deploy.ps1 -Status; rm x\"}"), null,
                false, true)).isEmpty();
        assertThat(r.match("shell_exec", args("{\"command\":\"tools\\\\build\\\\deploy.ps1 -status\"}"), null, false,
                true)).isEmpty();
    }

    @Test
    void 경로_패턴_한_단계와_여러_단계_역슬래시와_Windows_대소문자() {
        AutoApproveRules r = AutoApproveRules.of(null, List.of("Source/Scripts/**", "*.md", "docs/?.txt"), false);

        assertThat(r.match("file_edit", args("{\"path\":\"Source/Scripts/a/b.psc\"}"), null, false, true))
                .hasValue("approve_paths와 일치: Source/Scripts/**");
        assertThat(r.match("file_write", args("{\"path\":\"Source\\\\Scripts\\\\b.psc\"}"), null, false, true)).isPresent();
        assertThat(r.match("file_write", args("{\"path\":\"./README.md\"}"), null, false, true)).isPresent();
        assertThat(r.match("file_write", args("{\"path\":\"docs/README.md\"}"), null, false, true)).isEmpty();
        assertThat(r.match("file_write", args("{\"path\":\"docs/a.txt\"}"), null, false, true)).isPresent();
        assertThat(r.match("file_edit", args("{\"path\":\"Source/Scripts/../../secret.txt\"}"), null, false, true))
                .isEmpty();
        assertThat(r.match("file_edit", args("{\"path\":\"source/scripts/a.psc\"}"), null, false, true)).isEmpty();
        assertThat(r.match("file_edit", args("{\"path\":\"source/scripts/a.psc\"}"), null, true, true)).isPresent();
        // 경로 규칙은 셸 명령에, 명령 규칙은 파일 도구에 적용되지 않음
        assertThat(r.match("shell_exec", args("{\"command\":\"README.md\"}"), null, false, true)).isEmpty();
    }

    @Test
    void 읽기_전용은_PC가_판정하고_요청자와_서버_설정이_모두_허용할_때만() {
        JsonNode ls = args("{\"command\":\"Get-ChildItem\"}");
        AutoApproveRules on = AutoApproveRules.of(null, null, true);

        assertThat(on.match("shell_exec", ls, READ_ONLY, false, true)).hasValueSatisfying(s -> assertThat(s).contains("읽기 전용"));
        assertThat(on.match("shell_exec", ls, READ_ONLY, false, false)).isEmpty();
        assertThat(on.match("shell_exec", ls, new ToolPreview(null, false, List.of(), false), false, true)).isEmpty();
        assertThat(on.match("shell_exec", ls, null, false, true)).isEmpty();
        assertThat(AutoApproveRules.of(null, null, false).match("shell_exec", ls, READ_ONLY, false, true)).isEmpty();
        assertThat(on.match("ssh_exec", ls, READ_ONLY, false, true)).isEmpty();
    }

    @Test
    void 잘못된_입력은_INVALID_ARGUMENT() {
        assertThatThrownBy(() -> AutoApproveRules.of(List.of(" "), null, true)).isInstanceOf(AgentException.class);
        assertThatThrownBy(() -> AutoApproveRules.of(null, List.of("../x"), true)).hasMessageContaining("approve_paths");
        assertThatThrownBy(() -> AutoApproveRules.of(null, List.of("/etc/**"), true)).isInstanceOf(AgentException.class);
        assertThatThrownBy(() -> AutoApproveRules.of(null, List.of("C:\\x\\**"), true)).isInstanceOf(AgentException.class);
        assertThatThrownBy(() -> AutoApproveRules.of(Collections.nCopies(21, "ls"), null, true))
                .hasMessageContaining("최대 20개");
    }
}
