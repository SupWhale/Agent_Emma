package com.personalagent.orchestrator.dto;

import java.util.Set;

import com.personalagent.worker.dto.WorkerDefinition;

/**
 * 도구 호출 분기 문맥.
 *
 * @param tools        세션 도구 구성 (실행 위치 포함)
 * @param allowWorkers 메인 true, 워커 false (워커의 워커 호출 금지)
 * @param allowedTools 메인: 세션의 전체 도구, 워커: 해당 worker의 tools
 * @param statusPrefix 메인: "", 워커: "worker_xxx: "
 */
public record DispatchContext(SessionContext session, SessionTools tools, boolean allowWorkers,
                              Set<String> allowedTools, String statusPrefix) {

    /** 메인 오케스트레이터용. */
    public static DispatchContext main(SessionContext s, SessionTools tools) {
        return new DispatchContext(s, tools, true, Set.copyOf(tools.routes().keySet()), "");
    }

    /** 워커용. */
    public static DispatchContext worker(SessionContext s, WorkerDefinition w, SessionTools tools) {
        return new DispatchContext(s, tools, false, Set.copyOf(w.tools()), w.name() + ": ");
    }
}
