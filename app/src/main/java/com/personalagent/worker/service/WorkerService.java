package com.personalagent.worker.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import com.personalagent.common.support.RequestClocks;
import com.personalagent.host.service.HostRegistry;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.LoopCallbacks;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.orchestrator.dto.DispatchContext;
import com.personalagent.orchestrator.dto.LoopResult;
import com.personalagent.orchestrator.dto.LoopSpec;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.orchestrator.dto.SessionTools;
import com.personalagent.orchestrator.service.AgentLoop;
import com.personalagent.orchestrator.service.SessionToolsResolver;
import com.personalagent.orchestrator.service.ToolDispatcher;
import com.personalagent.orchestrator.support.LiveRelay;
import com.personalagent.redis.repository.OrchestratorRepository;
import com.personalagent.redis.repository.WorkerCallRepository;
import com.personalagent.tool.support.ToolErrors;
import com.personalagent.worker.dto.WorkerDefinition;
import com.personalagent.ws.service.WsSender;

/** 작업을 Worker(별도 루프)에 동기 위임한다. 실패는 예외 대신 ToolErrors JSON으로 반환한다. */
@Service
public class WorkerService {

    private final AgentLoop agentLoop;
    private final ToolDispatcher toolDispatcher;
    private final SessionToolsResolver sessionToolsResolver;
    private final WorkerCallRepository workerCallRepository;
    private final OrchestratorRepository orchestratorRepository;
    private final WsSender wsSender;
    private final ExecutorService workerExecutor;
    private final HostRegistry hostRegistry;
    private final RequestClocks clocks;

    public WorkerService(AgentLoop agentLoop, ToolDispatcher toolDispatcher, SessionToolsResolver sessionToolsResolver,
                         WorkerCallRepository workerCallRepository, OrchestratorRepository orchestratorRepository,
                         WsSender wsSender, @Qualifier("workerExecutor") ExecutorService workerExecutor,
                         HostRegistry hostRegistry, RequestClocks clocks) {
        this.agentLoop = agentLoop;
        this.toolDispatcher = toolDispatcher;
        this.sessionToolsResolver = sessionToolsResolver;
        this.workerCallRepository = workerCallRepository;
        this.orchestratorRepository = orchestratorRepository;
        this.wsSender = wsSender;
        this.workerExecutor = workerExecutor;
        this.hostRegistry = hostRegistry;
        this.clocks = clocks;
    }

    /**
     * Worker 실행. 성공 시 Worker의 최종 텍스트, 실패 시 WORKER_FAILED/INTERRUPTED 오류 JSON.
     * 제한 시간에는 worker 안의 승인을 기다린 시간을 넣지 않는다.
     */
    public String delegate(SessionContext ctx, WorkerDefinition worker, String task) {
        return delegate(ctx, worker, task, null);
    }

    /**
     * 작업 여러 개를 차례로 맡긴다 (docs/design/loop-control-design.md 4장). 결과: "[1/3] …\n\n[2/3] …".
     * 하나가 실패해도 나머지를 하고, 중단되면 거기서 멈춘다.
     */
    public String delegateAll(SessionContext ctx, WorkerDefinition worker, List<String> tasks, String context) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < tasks.size(); i++) {
            String result = delegate(ctx, worker, tasks.get(i), context);
            out.append(i == 0 ? "" : "\n\n").append('[').append(i + 1).append('/').append(tasks.size()).append("] ")
                    .append(result);
            if (Thread.currentThread().isInterrupted()
                    || ToolErrors.codeOf(result).filter("INTERRUPTED"::equals).isPresent()) {
                break;
            }
        }
        return out.toString();
    }

    /** 자식의 첫 사용자 메시지: 작업 지시 + (있으면) 상위 에이전트가 준 정보. */
    static String firstMessage(String task, String context) {
        return context == null || context.isBlank() ? task : task + "\n\n[상위 에이전트가 준 정보]\n" + context.strip();
    }

    /** Worker 실행 (context: 상위 에이전트가 준 정보, 없으면 null). */
    public String delegate(SessionContext ctx, WorkerDefinition worker, String task, String context) {
        String callId = UUID.randomUUID().toString();
        workerCallRepository.start(callId, worker.name(), ctx.sessionId(), task);
        orchestratorRepository.addCallId(callId);
        long start = System.currentTimeMillis();
        // cli 세션이면 worker의 파일 도구도 CLI에서 실행된다
        SessionTools tools = sessionToolsResolver.resolve(ctx);

        Future<LoopResult> future = workerExecutor.submit(() -> agentLoop.run(
                new LoopSpec(ctx.model(), worker.systemPrompt(),
                        tools.definitionsOf(worker.tools()), worker.maxSteps()),
                new ArrayList<>(List.of(AgentMessage.user(firstMessage(task, context)))),
                workerCallbacks(ctx, worker, tools)));
        try {
            LoopResult result = clocks.await(ctx.sessionId(), worker.timeout(), future);
            long used = System.currentTimeMillis() - start;
            if (result.status() == LoopResult.Status.COMPLETED) {
                workerCallRepository.finish(callId, used);
                return result.text();
            }
            workerCallRepository.markFailed(callId, "LOOP_LIMIT", used);
            return ToolErrors.of("WORKER_FAILED", worker.name() + " 최대 반복 횟수 초과");
        } catch (TimeoutException e) {
            future.cancel(true);
            workerCallRepository.markFailed(callId, "TIMEOUT", System.currentTimeMillis() - start);
            return ToolErrors.of("WORKER_FAILED", worker.name() + " 실행 시간 초과");
        } catch (ExecutionException e) {
            workerCallRepository.markFailed(callId, String.valueOf(e.getCause().getMessage()),
                    System.currentTimeMillis() - start);
            return ToolErrors.of("WORKER_FAILED", String.valueOf(e.getCause().getMessage()));
        } catch (InterruptedException e) {
            future.cancel(true);
            workerCallRepository.markFailed(callId, "INTERRUPTED", System.currentTimeMillis() - start);
            Thread.currentThread().interrupt();
            return ToolErrors.of("INTERRUPTED", "실행이 중단되었습니다");
        } finally {
            orchestratorRepository.removeCallId(callId);
        }
    }

    private LoopCallbacks workerCallbacks(SessionContext ctx, WorkerDefinition worker, SessionTools tools) {
        DispatchContext dc = DispatchContext.worker(ctx, worker, tools);
        // 워커의 모델 진행은 상태 줄(웹·CLI·작업 호스트)에만 보인다 (답변 조각은 보내지 않음)
        java.util.function.Supplier<String> screen = hostRegistry.screenOf(ctx);
        LiveRelay relay = HostRegistry.hasScreen(ctx) ? new LiveRelay(wsSender, screen, false, worker.name() + ": ") : null;
        return new LoopCallbacks() {
            @Override
            public void onMessage(AgentMessage message) {
                // Worker 내부 대화는 메인 대화에 저장하지 않는다
            }

            @Override
            public String dispatch(ToolCallRequest call) {
                return toolDispatcher.dispatch(dc, call);
            }

            @Override
            public void onStatus(AgentStatus status, String detail) {
                wsSender.status(screen.get(), status,
                        detail == null ? worker.name() : worker.name() + ": " + detail);
            }

            @Override
            public void onModelProgress(ModelProgress progress) {
                if (relay != null) {
                    relay.progress(progress);
                }
            }
        };
    }
}
