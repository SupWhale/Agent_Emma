package com.personalagent.orchestrator.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.personalagent.redis.repository.OrchestratorRepository;
import com.personalagent.redis.repository.WorkerCallRepository;

/** 서버 시작 시 이전 실행에서 중단된 워커 호출을 실패 처리한다. */
@Component
public class RecoveryRunner {

    private static final Logger log = LoggerFactory.getLogger(RecoveryRunner.class);

    private final OrchestratorRepository orchestratorRepository;
    private final WorkerCallRepository workerCallRepository;

    public RecoveryRunner(OrchestratorRepository orchestratorRepository, WorkerCallRepository workerCallRepository) {
        this.orchestratorRepository = orchestratorRepository;
        this.workerCallRepository = workerCallRepository;
    }

    /** workers_id에 남은 call_id를 FAILED로 표시하고 목록에서 제거한다. */
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        orchestratorRepository.ensureExists();
        for (String callId : orchestratorRepository.getRunningCallIds()) {
            log.info("recover interrupted worker call {}", callId);
            workerCallRepository.markFailed(callId, "서버 재시작으로 중단", 0);
            orchestratorRepository.removeCallId(callId);
        }
    }
}
