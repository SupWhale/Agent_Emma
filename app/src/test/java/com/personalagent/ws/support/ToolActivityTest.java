package com.personalagent.ws.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.tool.support.ToolErrors;
import com.personalagent.ws.protocol.ToolChange;
import com.personalagent.ws.protocol.ToolFailure;

/** 요청 1건의 실제 도구 실행 결과 집계. */
class ToolActivityTest {

    @Test
    void 변경_성공_실패를_구분하고_대상을_요약() {
        ToolActivity a = new ToolActivity(Set.of("file_edit", "shell_exec", "ssh_exec")::contains);
        a.accept(AgentMessage.assistant(null, List.of(
                new ToolCallRequest("c1", "file_read", "{\"path\":\"a.txt\"}"),
                new ToolCallRequest("c2", "file_edit", "{\"path\":\"calc.py\",\"old_str\":\"x\",\"new_str\":\"y\"}"),
                new ToolCallRequest("c3", "shell_exec", "{\"command\":\"npm   test\"}"),
                new ToolCallRequest("c4", "ssh_exec", "{\"host\":\"home\",\"command\":\"df -h\"}"))));
        a.accept(AgentMessage.tool("c1", "file_read", "내용"));
        a.accept(AgentMessage.tool("c2", "file_edit", "{\"replaced\":1}"));
        a.accept(AgentMessage.tool("c3", "shell_exec", "{\"exit_code\":0,\"stdout\":\"\",\"stderr\":\"\"}"));
        a.accept(AgentMessage.tool("c4", "ssh_exec", ToolErrors.rejected("사용자가 승인하지 않아")));

        assertThat(a.toolCount()).isEqualTo(4);
        assertThat(a.changes()).containsExactly(new ToolChange("file_edit", "calc.py"),
                new ToolChange("shell_exec", "npm test"));
        assertThat(a.failures()).containsExactly(new ToolFailure("ssh_exec", "REJECTED"));
    }

    @Test
    void worker는_위임으로_표시() {
        assertThat(ToolActivity.target("worker_file", null)).isEqualTo("위임");
        assertThat(ToolActivity.target("file_write", new ToolCallRequest("c", "file_write", "{bad"))).isEmpty();
    }
}
