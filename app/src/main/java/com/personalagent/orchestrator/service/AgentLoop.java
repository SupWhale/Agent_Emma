package com.personalagent.orchestrator.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.ModelCallListener;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelProgress;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.model.exception.ContextExceededException;
import com.personalagent.model.exception.ModelOutputLimitException;
import com.personalagent.model.service.ModelRouter;
import com.personalagent.orchestrator.LoopCallbacks;
import com.personalagent.orchestrator.dto.AgentStatus;
import com.personalagent.orchestrator.dto.LoopResult;
import com.personalagent.orchestrator.dto.LoopSpec;
import com.personalagent.orchestrator.support.ChangeClaimDetector;
import com.personalagent.orchestrator.support.CodeAnswerDetector;
import com.personalagent.orchestrator.support.NextActionDetector;
import com.personalagent.tool.dto.ShellResult;
import com.personalagent.tool.service.ChangeTools;
import com.personalagent.tool.support.TextLimit;
import com.personalagent.tool.support.ToolErrors;

/** 메인 Orchestrator와 Worker가 공유하는 에이전트 루프 엔진. */
@Component
public class AgentLoop {

    private static final Logger log = LoggerFactory.getLogger(AgentLoop.class);

    /** 거절 뒤 모델이 빈 답을 내면 대신 쓰는 답. */
    static final String REJECTED_FALLBACK =
            "요청한 작업 중 승인되지 않은 작업이 있어 실행하지 않았습니다. 진행하려면 승인하거나 다른 방법을 알려 주세요.";

    /** 이 오류가 나면 같은 응답의 나머지를 실행하지 않고, 도구 없이 보고하고 끝낸다. */
    static final Set<String> STOPPING_ERRORS = Set.of("REJECTED", "BLOCKED");

    /** 같은 응답 안에서 거절된 작업 뒤에 오는 도구 호출의 결과. */
    static final String SKIPPED_RESULT =
            ToolErrors.of("SKIPPED", "앞선 작업이 승인되지 않아 이 작업도 실행하지 않았습니다(변경 없음)");

    /** 끼워 넣은 메시지를 넣고 모델을 부를 때의 상태 설명. */
    static final String STEER_DETAIL = "끼워 넣은 메시지 반영";

    /** 파일에 코드를 쓰는 도구 (코드를 답에만 적었는지 볼 때). */
    static final Set<String> WRITE_TOOLS = Set.of("file_write", "file_edit");

    /** 요청 메시지 끝에 붙이는 지적 목록의 머리말 (MCP retry 거절 사유, 저장하지 않음). */
    static final String NOTES_HEADER = "[이번 작업에서 요청자에게 받은 지적: 작업이 끝날 때까지 모든 파일과 단계에서 지킵니다]";

    /** 출력 한도를 넘은 뒤 한 번 되묻는 말 (저장하지 않음). */
    static String outputLimitNudge(int maxOutputTokens) {
        return "직전 응답이 출력 한도(약 " + maxOutputTokens + "토큰)를 넘어 잘렸고, 저장·실행되지 않았습니다. "
                + "더 짧게 답하거나, 큰 파일은 한 번에 쓰지 말고 여러 번에 나눠 작성하세요(file_write로 앞부분을 쓴 뒤 append: true로 이어 씀).";
    }

    /** 도구 호출 없이 끝내려는 답을 다시 묻는 최대 횟수 (요청 1건). */
    static final int MAX_CONTINUE_NUDGES = 3;

    /** 빈 답을 다시 물을 때 이력에 그 답 대신 넣는 말 (역할이 번갈아 오게, 저장하지 않음). */
    static final String EMPTY_REPLY = "(빈 응답)";

    /**
     * 도구 호출 없이 끝내려는 답이 작업을 마친 답이 아니면 다시 물을 말 (저장하지 않음), 아니면 빈 값.
     * 해석하지 못한 도구 호출 문법을 지운 답, 빈 답, "다음에 할 일"만 말한 답({@link NextActionDetector})이 해당한다.
     */
    static Optional<String> continueNudge(ModelReply reply) {
        String why;
        if (reply.droppedToolMarkup()) {
            why = "방금 응답의 도구 호출을 형식 문제로 해석하지 못해 실행하지 못했습니다. 같은 도구를 다시 호출하세요.";
        } else if (reply.text() == null || reply.text().isBlank()) {
            why = "방금 응답이 비어 있었습니다(도구 호출도 없음). 하던 작업에 필요한 도구를 호출하세요.";
        } else if (NextActionDetector.announcesNextAction(reply.text())) {
            why = "방금 답은 다음에 할 작업을 말하고 끝났지만 도구를 호출하지 않아 이대로면 작업이 멈춥니다. "
                    + "말한 작업을 지금 도구로 실행하세요.";
        } else {
            return Optional.empty();
        }
        return Optional.of("[자동 진행] " + why + " 작업을 모두 마쳤다면 결과만 짧게 다시 답하고, "
                + "사용자의 결정이 꼭 필요하면 질문으로 답하세요. 이 메시지는 사용자에게 보이지 않으니 언급하거나 사과하지 마세요.");
    }

    /** 반복 한도에 닿은 뒤 보고를 받으려고 덧붙이는 말 (저장하지 않음). */
    static String limitReportNudge(int maxSteps) {
        return "도구 사용 단계 한도(" + maxSteps + "단계)에 도달해 더 이상 도구를 쓸 수 없습니다. 도구 없이, "
                + "지금까지 실제로 한 일(도구 결과로 확인된 것만)과 아직 남은 일을 요청자가 이어서 맡길 수 있게 짧게 보고하세요.";
    }

    private final ModelRouter modelRouter;
    private final ContextFitter contextFitter;
    private final ChangeTools changeTools;
    private final int maxOutputChars;

    public AgentLoop(ModelRouter modelRouter, ContextFitter contextFitter, ChangeTools changeTools,
                     AgentProperties props) {
        this.modelRouter = modelRouter;
        this.contextFitter = contextFitter;
        this.changeTools = changeTools;
        this.maxOutputChars = props.tools().maxOutputChars();
    }

    /**
     * 텍스트 응답이 나올 때까지 모델 호출 → 도구 실행을 반복한다.
     * history에 생성된 메시지를 추가하며, 인터럽트되면 AgentException(REQUEST_TIMEOUT)으로 종료한다.
     * 위험 작업이 거절(REJECTED)되거나 금지 명령(BLOCKED)이면 같은 응답의 나머지 도구 호출은 실행하지 않고(SKIPPED),
     * 도구 없이 한 번 더 모델을 호출해 결과를 보고하게 한 뒤 끝낸다 (다른 도구로 우회하는 것을 막기 위함).
     * 응답이 출력 한도를 넘으면 잘린 응답은 버리고 한 번 되묻는다. 두 번째면 MODEL_OUTPUT_LIMIT.
     * 도구 없이 끝내려 할 때 {@link LoopCallbacks#beforeFinish()}가 할 말을 주면 한 번 되묻고,
     * 그 답이 빈 답이거나 해석하지 못한 도구 호출만 냈거나 "다음에 할 일"만 말했으면 끝내지 않고 다시 묻는다
     * ({@link #continueNudge}, 요청당 {@link #MAX_CONTINUE_NUDGES}번까지, 저장하지 않음).
     * 도구 결과가 {@link LoopCallbacks#stopAfter} 조건에 맞으면 그 응답의 도구 호출까지만 실행하고 모델 없이 끝낸다.
     * 대화형 pa에서 파일에 쓸 코드를 답에만 적고 file_write·file_edit를 부르지 않았으면 한 번 되묻는다
     * ({@link CodeAnswerDetector}).
     * 사용자가 실행 중에 끼워 넣은 메시지({@link LoopCallbacks#takeSteers})는 모델을 부르기 전에 사용자 메시지로 넣고,
     * 그 메시지가 남은 채로 끝내려 하면 답을 저장한 뒤 넣고 계속한다 (마지막 단계 제외).
     * {@link LoopCallbacks#taskNotes()}(MCP retry 거절 사유)는 모델을 부를 때마다 이번 요청 메시지 끝에 붙인다(저장하지 않음).
     */
    public LoopResult run(LoopSpec spec, List<AgentMessage> history, LoopCallbacks cb) {
        boolean claimChecked = false;
        boolean codeChecked = false;
        boolean finishChecked = false;
        boolean outputLimitNudged = false;
        boolean steered = false;
        int continueNudges = 0;
        int request = lastUserIndex(history);
        for (int step = 0; step < spec.maxSteps(); step++) {
            checkInterrupted();
            cb.onStep(step + 1, spec.maxSteps());
            boolean injected = injectSteers(history, cb) || steered;
            cb.onStatus(AgentStatus.THINKING, injected ? STEER_DETAIL : null);
            steered = false;

            ModelReply reply;
            try {
                reply = callModel(spec, history, request, cb);
            } catch (ModelOutputLimitException e) {
                if (outputLimitNudged || step >= spec.maxSteps() - 1) {
                    throw new AgentException(ErrorCode.MODEL_OUTPUT_LIMIT, "모델 응답이 출력 한도(약 "
                            + e.maxOutputTokens() + "토큰)를 다시 넘었습니다. 작업을 더 작게 나눠 요청하세요", e);
                }
                outputLimitNudged = true;
                log.info("model output hit the limit; asking the model to split the work");
                history.add(AgentMessage.user(outputLimitNudge(e.maxOutputTokens())));
                continue;
            }
            List<ToolCallRequest> calls = normalizeIds(reply.toolCalls());

            // 변경 도구를 실행하지 않고 "수정했습니다"라고 답하면, 그 답은 저장하지 않고 한 번 되묻는다
            if (calls.isEmpty() && !claimChecked && step < spec.maxSteps() - 1
                    && claimsUnexecutedChange(spec, history, reply.text())) {
                claimChecked = true;
                // 가로챈 답은 사용자에게 가지 않으므로, 나중에 확인할 수 있게 앞부분을 남긴다
                log.info("final answer claims a change that was not executed; asking the model to verify: {}",
                        preview(reply.text()));
                history.add(AgentMessage.assistant(reply.text(), List.of()));
                history.add(AgentMessage.user(ChangeClaimDetector.NUDGE));
                continue;
            }

            // 미리 승인한 명령을 다 부르지 않고 끝내려 하면 한 번 되묻는다 (MCP 작업)
            if (calls.isEmpty() && !finishChecked && step < spec.maxSteps() - 1) {
                Optional<String> nudge = cb.beforeFinish();
                if (nudge.isPresent()) {
                    finishChecked = true;
                    log.info("final answer left pre-approved commands unexecuted; asking the model once: {}",
                            preview(reply.text()));
                    if (reply.text() != null && !reply.text().isBlank()) {
                        history.add(AgentMessage.assistant(reply.text(), List.of()));
                    }
                    history.add(AgentMessage.user(nudge.get()));
                    continue;
                }
            }

            // 빈 답, 해석하지 못한 도구 호출만 낸 답, "다음에 할 일"만 말한 답이면 끝내지 않고 다시 묻는다
            if (calls.isEmpty() && continueNudges < MAX_CONTINUE_NUDGES && step < spec.maxSteps() - 1
                    && !spec.tools().isEmpty()) {
                Optional<String> nudge = continueNudge(reply);
                if (nudge.isPresent()) {
                    continueNudges++;
                    log.info("reply ended without a tool call (dropped tool markup: {}); asking the model to continue: {}",
                            reply.droppedToolMarkup(), preview(reply.text()));
                    boolean empty = reply.text() == null || reply.text().isBlank();
                    history.add(AgentMessage.assistant(empty ? EMPTY_REPLY : reply.text(), List.of()));
                    history.add(AgentMessage.user(nudge.get()));
                    continue;
                }
            }

            // 대화형 pa에서 코드를 답에만 적고 파일에 쓰지 않았으면, 그 답은 저장하지 않고 한 번 되묻는다
            if (calls.isEmpty() && !codeChecked && step < spec.maxSteps() - 1
                    && showsUnwrittenCode(spec, history, reply.text())) {
                codeChecked = true;
                log.info("final answer showed code that was not written to a file; asking the model once: {}",
                        preview(reply.text()));
                history.add(AgentMessage.assistant(reply.text(), List.of()));
                history.add(AgentMessage.user(CodeAnswerDetector.NUDGE));
                continue;
            }

            AgentMessage assistant = AgentMessage.assistant(reply.text(), calls);
            cb.onMessage(assistant);
            history.add(assistant);

            if (calls.isEmpty()) {
                if (step < spec.maxSteps() - 1 && injectSteers(history, cb)) {
                    steered = true;
                    continue;
                }
                return new LoopResult(LoopResult.Status.COMPLETED, reply.text() == null ? "" : reply.text());
            }

            boolean rejected = false;
            Optional<String> stop = Optional.empty();
            for (ToolCallRequest call : calls) {
                String result = rejected ? SKIPPED_RESULT : truncate(cb.dispatch(call));
                AgentMessage tool = AgentMessage.tool(call.id(), call.name(), result);
                cb.onMessage(tool);
                history.add(tool);
                rejected |= ToolErrors.codeOf(result).filter(STOPPING_ERRORS::contains).isPresent();
                if (stop.isEmpty()) {
                    stop = cb.stopAfter(call, result);
                }
                checkInterrupted();
            }
            if (rejected) {
                return reportAfterRejection(spec, history, request, cb);
            }
            if (stop.isPresent()) {
                return finishWith(stop.get(), history, cb);
            }
        }
        return new LoopResult(LoopResult.Status.LIMIT_EXCEEDED,
                spec.reportOnLimit() ? reportOnLimit(spec, history, request, cb) : null);
    }

    /**
     * 파일에 쓸 코드를 답에만 적었는지 (docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-2, {@link CodeAnswerDetector}).
     * 사양이 켰고(대화형 pa) 파일 쓰기 도구가 있는데 이번 요청에서 성공한 file_write·file_edit가 없을 때만 본다.
     */
    static boolean showsUnwrittenCode(LoopSpec spec, List<AgentMessage> history, String text) {
        return spec.checkCodeAnswer() && CodeAnswerDetector.showsCode(text)
                && spec.tools().stream().anyMatch(t -> WRITE_TOOLS.contains(t.name())) && !wroteFile(history);
    }

    /** 이번 요청(마지막 USER 메시지 이후)에서 file_write·file_edit가 성공했는지. */
    private static boolean wroteFile(List<AgentMessage> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            AgentMessage m = history.get(i);
            if (m.role() == Role.USER) {
                return false;
            }
            if (m.role() == Role.TOOL && WRITE_TOOLS.contains(m.toolName()) && ToolErrors.codeOf(m.result()).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 요청자가 이번 작업에서 준 지적을 요청 메시지(request) 끝에 붙인 사본 (docs/feedback/10_엠마_피드백_데스크톱앱.md 5.1-4).
     * 지적이 없으면 history 그대로. 원본 이력과 대화 기록은 바꾸지 않는다.
     */
    static List<AgentMessage> withNotes(List<AgentMessage> history, int request, List<String> notes) {
        if (notes.isEmpty() || request < 0 || request >= history.size()) {
            return history;
        }
        AgentMessage m = history.get(request);
        StringBuilder text = new StringBuilder(m.text() == null ? "" : m.text()).append("\n\n").append(NOTES_HEADER);
        notes.forEach(n -> text.append("\n- ").append(n));
        List<AgentMessage> copy = new ArrayList<>(history);
        copy.set(request, AgentMessage.user(text.toString()));
        return copy;
    }

    private static int lastUserIndex(List<AgentMessage> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if (history.get(i).role() == Role.USER) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 정해진 도구 호출 실행 결과 (MCP commands).
     *
     * @param total    정해진 호출 수
     * @param executed 실행한 호출 수
     * @param failed   실패한 호출 수 (도구 오류 또는 0이 아닌 종료 코드)
     * @param stop     끝 조건이 맞았으면 그 말 (없으면 null)
     * @param failure  실패로 멈췄으면 그 호출 (예: "#2: exit code 1"), 아니면 null
     */
    public record FixedRun(int total, int executed, int failed, String stop, String failure) {

        /** 서버가 만드는 결과 보고. */
        public String summary() {
            StringBuilder b = new StringBuilder("명령 " + total + "개 중 " + executed + "개 실행, 실패 " + failed + ".");
            if (failure != null) {
                b.append(" ").append(failure).append("에서 멈췄습니다.");
            }
            if (stop != null) {
                b.append(" ").append(stop);
            }
            return b.toString();
        }
    }

    /**
     * 정해진 도구 호출을 모델 없이 차례로 실행한다 (MCP commands). 호출마다 assistant(도구 호출 1개)와 tool 메시지를 남겨
     * 이력이 모델이 부른 것과 같은 모양이 되게 한다(멈추면 뒤 호출은 남기지 않음).
     * stopOnError면 도구 오류나 0이 아닌 종료 코드에서 멈추고, {@link LoopCallbacks#stopAfter}가 맞으면 멈춘다.
     */
    public FixedRun runFixed(List<ToolCallRequest> calls, boolean stopOnError, List<AgentMessage> history,
                             LoopCallbacks cb) {
        int executed = 0;
        int failed = 0;
        for (int i = 0; i < calls.size(); i++) {
            checkInterrupted();
            ToolCallRequest call = calls.get(i);
            AgentMessage assistant = AgentMessage.assistant(null, List.of(call));
            cb.onMessage(assistant);
            history.add(assistant);
            String result = truncate(cb.dispatch(call));
            AgentMessage tool = AgentMessage.tool(call.id(), call.name(), result);
            cb.onMessage(tool);
            history.add(tool);
            executed++;
            Optional<String> error = ToolErrors.codeOf(result);
            Optional<ShellResult> shell = ShellResult.parse(result);
            boolean fail = error.isPresent() || shell.map(ShellResult::failed).orElse(false);
            if (fail) {
                failed++;
            }
            Optional<String> stop = cb.stopAfter(call, result);
            if (stop.isPresent()) {
                return new FixedRun(calls.size(), executed, failed, stop.get(), null);
            }
            if (fail && stopOnError) {
                String why = error.map(code -> "오류 " + code)
                        .orElseGet(() -> "exit code " + shell.orElseThrow().exitCode());
                return new FixedRun(calls.size(), executed, failed, null, "#" + (i + 1) + "(" + why + ")");
            }
        }
        return new FixedRun(calls.size(), executed, failed, null, null);
    }

    /** 모델을 다시 부르지 않고 이 말을 답으로 남기고 끝낸다. */
    private static LoopResult finishWith(String text, List<AgentMessage> history, LoopCallbacks cb) {
        AgentMessage assistant = AgentMessage.assistant(text, List.of());
        cb.onMessage(assistant);
        history.add(assistant);
        return new LoopResult(LoopResult.Status.COMPLETED, text);
    }

    /**
     * 반복 한도에 닿은 뒤 도구 없이 한 번 더 불러 한 일과 남은 일을 보고하게 한다. 보고는 대화에 저장해 이어갈 때 참고하게 한다.
     * 보고를 받지 못하면 null (원래 오류 LOOP_LIMIT은 그대로).
     */
    private String reportOnLimit(LoopSpec spec, List<AgentMessage> history, int request, LoopCallbacks cb) {
        checkInterrupted();
        cb.onStatus(AgentStatus.THINKING, null);
        history.add(AgentMessage.user(limitReportNudge(spec.maxSteps())));
        try {
            ModelReply reply = callModel(spec.withoutTools(), history, request, cb);
            if (reply.text() == null || reply.text().isBlank()) {
                return null;
            }
            AgentMessage assistant = AgentMessage.assistant(reply.text(), List.of());
            cb.onMessage(assistant);
            history.add(assistant);
            return reply.text();
        } catch (RuntimeException e) {
            checkInterrupted();
            log.warn("report after loop limit failed: {}", e.toString());
            return null;
        }
    }

    /**
     * 답변이 변경 완료를 말하는데, 변경 도구를 쓸 수 있었음에도 이번 요청에서 성공한 변경 도구가 없으면 true.
     * "이번 요청"은 마지막 USER 메시지 이후다.
     */
    boolean claimsUnexecutedChange(LoopSpec spec, List<AgentMessage> history, String text) {
        if (!ChangeClaimDetector.claimsChange(text)
                || spec.tools().stream().noneMatch(t -> changeTools.isChanging(t.name()))) {
            return false;
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            AgentMessage m = history.get(i);
            if (m.role() == Role.USER) {
                break;
            }
            if (m.role() == Role.TOOL && changeTools.isChanging(m.toolName())
                    && ToolErrors.codeOf(m.result()).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /** 거절 뒤 도구 없이 결과를 보고하게 한다. 모델이 그래도 도구를 호출하면 무시하고 텍스트만 쓴다. */
    private LoopResult reportAfterRejection(LoopSpec spec, List<AgentMessage> history, int request, LoopCallbacks cb) {
        checkInterrupted();
        cb.onStatus(AgentStatus.THINKING, null);
        String text;
        try {
            ModelReply reply = callModel(spec.withoutTools(), history, request, cb);
            text = reply.text() == null || reply.text().isBlank() ? REJECTED_FALLBACK : reply.text();
        } catch (ModelOutputLimitException e) {
            text = REJECTED_FALLBACK;
        }
        AgentMessage assistant = AgentMessage.assistant(text, List.of());
        cb.onMessage(assistant);
        history.add(assistant);
        return new LoopResult(LoopResult.Status.COMPLETED, text);
    }

    /**
     * 컨텍스트 크기에 맞춘 이력으로 모델 호출. 모델 서버가 초과로 거부하면 절반 예산으로 한 번 다시 시도하고,
     * 그래도 거부하면 CONTEXT_EXCEEDED. 요청자의 지적({@link LoopCallbacks#taskNotes()})은 요청 메시지(request) 끝에 붙인다.
     * 사양이 생각을 껐으면({@link LoopSpec#thinking()}) 생각 없이 부른다.
     */
    private ModelReply callModel(LoopSpec spec, List<AgentMessage> messages, int request, LoopCallbacks cb) {
        List<AgentMessage> history = withNotes(messages, request, cb.taskNotes());
        ModelCallListener listener = new ModelCallListener() {
            @Override
            public void onProgress(ModelProgress progress) {
                cb.onModelProgress(progress);
            }

            @Override
            public void onText(String delta) {
                cb.onModelText(delta);
            }
        };
        try {
            return call(spec, contextFitter.fit(spec, history, false), listener);
        } catch (ContextExceededException e) {
            log.warn("context exceeded, retrying with a smaller history: {}", e.getMessage());
        }
        try {
            return call(spec, contextFitter.fit(spec, history, true), listener);
        } catch (ContextExceededException e) {
            throw new AgentException(ErrorCode.CONTEXT_EXCEEDED, ErrorCode.CONTEXT_EXCEEDED.defaultMessage(), e);
        }
    }

    private ModelReply call(LoopSpec spec, List<AgentMessage> input, ModelCallListener listener) {
        return spec.thinking()
                ? modelRouter.call(spec.modelName(), spec.systemPrompt(), input, spec.tools(), listener)
                : modelRouter.callWithoutThinking(spec.modelName(), spec.systemPrompt(), input, spec.tools(), listener);
    }

    /** 빈 id는 call_ + UUID 8자리로 채우고, 한 응답 안의 중복 id를 새 id로 바꾼다. */
    static List<ToolCallRequest> normalizeIds(List<ToolCallRequest> calls) {
        List<ToolCallRequest> result = new ArrayList<>(calls.size());
        Set<String> seen = new HashSet<>();
        for (ToolCallRequest c : calls) {
            String id = c.id();
            while (id == null || id.isBlank() || !seen.add(id)) {
                id = "call_" + UUID.randomUUID().toString().substring(0, 8);
            }
            result.add(new ToolCallRequest(id, c.name(), c.argumentsJson()));
        }
        return result;
    }

    /** 로그용: 줄바꿈을 공백으로 바꾸고 200자까지. */
    static String preview(String text) {
        if (text == null) {
            return "";
        }
        String flat = text.replaceAll("\\s+", " ").strip();
        return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
    }

    /** 최대 길이를 넘는 결과는 앞 1/3과 뒤 2/3만 남긴다 (끝에 나오는 오류·완료 줄이 남게). */
    String truncate(String result) {
        if (result == null) {
            return "";
        }
        return TextLimit.headTail(result, maxOutputChars);
    }

    /**
     * 끼워 넣은 메시지를 사용자 메시지로 저장·추가한다. 바로 앞이 사용자 메시지면 같은 역할이 이어지지 않게 다음 기회로 미룬다.
     *
     * @return 넣은 메시지가 있는지
     */
    private static boolean injectSteers(List<AgentMessage> history, LoopCallbacks cb) {
        if (!history.isEmpty() && history.getLast().role() == Role.USER) {
            return false;
        }
        List<String> steers = cb.takeSteers();
        for (String text : steers) {
            AgentMessage message = AgentMessage.user(text);
            cb.onMessage(message);
            history.add(message);
        }
        return !steers.isEmpty();
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new AgentException(ErrorCode.REQUEST_TIMEOUT);
        }
    }
}
