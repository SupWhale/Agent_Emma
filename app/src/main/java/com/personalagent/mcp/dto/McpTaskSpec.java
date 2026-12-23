package com.personalagent.mcp.dto;

import java.util.List;
import java.util.regex.Pattern;

import com.personalagent.mcp.service.McpTask;
import com.personalagent.mcp.service.McpTaskService;
import com.personalagent.orchestrator.dto.ToolFilter;

/**
 * run_task 요청 내용 ({@code agent:mcp_task_spec:{task_id}}, loop-control-design.md 3.1).
 * 서버가 재시작되면 대기 중이던 작업을 이것으로 다시 만든다.
 *
 * @param chatId 작업을 넣을 때 정한 대화 (새 대화면 그때 만든 것)
 * @param tools  run_task의 tools를 펼친 패턴 (없으면 null: 모든 도구)
 * @param server commands를 실행할 ssh_exec host (없으면 null)
 * @param unattended 승인할 사람이 없는 작업 (예약)
 * @param thinking 생각을 끈 작업이면 false. 켰으면 null (이 항목이 없던 때 저장한 요청·예약도 켠 것으로 읽힘)
 */
public record McpTaskSpec(String instruction, Long chatId, String client, int maxSteps, List<String> approveCommands,
                   List<String> approvePaths, boolean readOnly, String source, List<String> commands,
                   boolean stopOnError, Integer commandTimeoutSec, String stopWhen, Integer outputTailLines,
                   List<String> tools, String server, boolean unattended, Boolean thinking) {

    public static McpTaskSpec of(McpTask task) {
        return of(task.instruction(), task.chatId(), task.client(), task.maxSteps(), task.options());
    }

    /** 예약 등록에도 쓴다: 아직 작업이 없는 요청 (대화는 예약의 대화). */
    public static McpTaskSpec of(String instruction, Long chatId, String client, int maxSteps, McpTaskService.RunOptions o) {
        AutoApproveRules r = o.rules();
        return new McpTaskSpec(instruction, chatId, client, maxSteps, r.commands(), r.paths(), r.readOnly(), r.source(),
                o.commands(), o.stopOnError(), o.commandTimeoutSec(), o.stopWhen() == null ? null : o.stopWhen().pattern(),
                o.outputTailLines(), o.tools() == null ? null : o.tools().patterns(), o.sshHost(), o.unattended(),
                o.thinking() ? null : Boolean.FALSE);
    }

    public McpTaskService.RunOptions options() {
        return new McpTaskService.RunOptions(new AutoApproveRules(approveCommands, approvePaths, readOnly, source),
                maxSteps, commands, stopOnError, commandTimeoutSec,
                stopWhen == null ? null : Pattern.compile(stopWhen), outputTailLines,
                tools == null ? null : new ToolFilter(tools), server, unattended, thinking == null || thinking);
    }
}
