package com.personalagent.orchestrator;

import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.dto.ApprovalDecision;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.tool.dto.ToolPreview;

/**
 * 서버 위험 도구 실행 전 승인. 웹·CLI 세션은 WebSocket으로 사용자에게, MCP 작업은 호출한 에이전트에게 받는다.
 * ToolDispatcher가 세션 유형으로 구현을 고른다.
 */
public interface ToolApprover {

    /** 승인을 요청하고 결정될 때까지 기다린다. 인터럽트되면 인터럽트 상태를 유지한 채 거절을 반환한다. */
    ApprovalDecision requestAndWait(SessionContext session, ToolCallRequest call);

    /** 미리 확인한 결과(diff·경고·읽기 전용 여부)와 함께 승인을 요청한다. 기본은 미리보기를 쓰지 않는다. */
    default ApprovalDecision requestAndWait(SessionContext session, ToolCallRequest call, ToolPreview preview) {
        return requestAndWait(session, call);
    }
}
