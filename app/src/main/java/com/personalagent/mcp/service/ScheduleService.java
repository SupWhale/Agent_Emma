package com.personalagent.mcp.service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import com.personalagent.chat.service.ChatService;
import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.common.support.TimeProvider;
import com.personalagent.config.AgentProperties;
import com.personalagent.mcp.controller.McpTools;
import com.personalagent.mcp.dto.McpTaskSpec;
import com.personalagent.mcp.dto.McpTaskStatus;
import com.personalagent.mcp.entity.Schedule;
import com.personalagent.mcp.repository.ScheduleRepository;
import com.personalagent.mcp.support.McpTaskCodec;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.ws.service.ChatNotifier;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * 예약 작업 (docs/design/background-schedule-design.md 3장). 30초마다 때가 된 예약을 MCP 작업으로 실행하고,
 * 끝난 실행은 notify에 따라 그 예약의 대화에 알림을 남긴다. 예약 작업은 승인할 사람이 없다(RunOptions.unattended).
 */
@Service
public class ScheduleService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleService.class);

    static final Duration TICK = Duration.ofSeconds(30);
    /** 이만큼 넘게 늦은 실행(서버가 꺼져 있었음)은 하지 않는다. */
    static final Duration MISFIRE_GRACE = Duration.ofMinutes(10);
    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    static final Set<String> MACROS = Set.of("@hourly", "@daily", "@weekly", "@monthly");
    static final String ALWAYS = "always";
    static final String PROBLEMS = "problems";
    static final String MISSED = "missed";
    static final String NOT_STARTED = "not_started";
    static final int MAX_RESULT_CHARS = 500;

    private final ScheduleRepository repository;
    private final McpTaskService taskService;
    private final McpTaskRegistry registry;
    private final McpTaskCodec codec;
    private final ChatService chatService;
    private final ChatNotifier notifier;
    private final TimeProvider time;
    private final String userId;
    private ScheduledExecutorService ticker;

    public ScheduleService(ScheduleRepository repository, McpTaskService taskService, McpTaskRegistry registry,
                           McpTaskCodec codec, ChatService chatService, ChatNotifier notifier, TimeProvider time,
                           AgentProperties props) {
        this.repository = repository;
        this.taskService = taskService;
        this.registry = registry;
        this.codec = codec;
        this.chatService = chatService;
        this.notifier = notifier;
        this.time = time;
        this.userId = props.auth().userId();
    }

    @PostConstruct
    void start() {
        ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "schedule-ticker");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleWithFixedDelay(() -> {
            try {
                tick(time.now());
            } catch (RuntimeException e) {
                log.warn("schedule tick failed", e);
            }
        }, TICK.toMillis(), TICK.toMillis(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (ticker != null) {
            ticker.shutdownNow();
        }
    }

    /**
     * schedule_task: 등록·변경 (같은 이름이면 바꿈). 처음이면 그 예약의 대화를 만든다.
     *
     * @param request run_task와 같은 검사를 거친 요청
     * @param notify  always·problems. null이면 instruction이 있으면 always, 아니면 problems
     */
    public Map<String, Object> save(String name, String cron, Boolean enabled, String notify,
                                    McpTools.TaskRequest request) {
        String n = name == null ? "" : name.strip();
        if (!NAME.matcher(n).matches()) {
            throw invalid("name은 1~64자 소문자·숫자·_·-이고 소문자나 숫자로 시작해야 합니다");
        }
        String c = cron == null ? "" : cron.strip().replaceAll("\\s+", " ");
        CronExpression expression = cronOf(c);
        if (notify != null && !ALWAYS.equals(notify) && !PROBLEMS.equals(notify)) {
            throw invalid("notify는 always 또는 problems입니다");
        }
        Schedule s = repository.findByUserIdAndName(userId, n).orElseGet(() -> new Schedule(userId, n,
                chatService.createTitled(userId, ClientInfo.MCP, "[예약] " + n).getPid()));
        McpTaskSpec spec = McpTaskSpec.of(request.instruction(), s.getChatId(), request.client(), request.maxSteps(),
                request.options().unattendedCopy());
        s.update(c, codec.specJson(spec), notify != null ? notify : request.instruction() != null ? ALWAYS : PROBLEMS,
                enabled == null || enabled, next(expression, time.now()));
        return view(repository.save(s));
    }

    /** list_schedules. */
    public Map<String, Object> list() {
        return Map.of("schedules", repository.findByUserIdOrderByNameAsc(userId).stream().map(this::view).toList());
    }

    /** delete_schedule. 그 대화와 진행 중인 실행은 그대로 둔다. */
    public Map<String, Object> delete(String name) {
        Schedule s = repository.findByUserIdAndName(userId, name == null ? "" : name.strip())
                .orElseThrow(() -> invalid("예약이 없습니다: " + name + ". list_schedules로 확인하세요"));
        repository.delete(s);
        return Map.of("deleted", s.getName());
    }

    /** 끝난 실행을 정리하고, 때가 된 예약을 실행한다. 확인 스레드와 테스트가 같이 부를 수 있어 한 번에 하나씩. */
    synchronized void tick(OffsetDateTime now) {
        for (Schedule s : repository.findByUserIdOrderByNameAsc(userId)) {
            try {
                track(s);
                if (s.isEnabled() && s.getNextRun() != null && !s.getNextRun().isAfter(now.toLocalDateTime())) {
                    runDue(s, now);
                }
            } catch (RuntimeException e) {
                log.warn("schedule {} failed: {}", s.getName(), e.toString());
            }
        }
    }

    /** 직전 실행이 끝났으면 상태를 기록하고 알린다. */
    private void track(Schedule s) {
        if (s.getLastTaskId() == null || !unfinished(s.getLastStatus())) {
            return;
        }
        Map<String, Object> view;
        try {
            view = taskService.view(s.getLastTaskId(), null);
        } catch (AgentException e) {
            s.setLastStatus("unknown");   // 작업 기록이 사라짐 (보관 기간이 지남)
            repository.save(s);
            return;
        }
        String status = String.valueOf(view.get("status"));
        if (!unfinished(status)) {
            finished(s, view);
        }
    }

    private void runDue(Schedule s, OffsetDateTime now) {
        LocalDateTime due = s.getNextRun();
        s.setNextRun(next(cronOf(s.getCron()), now));
        if (s.getLastTaskId() != null && registry.find(s.getLastTaskId()).isPresent()) {
            log.info("schedule {} skipped: previous run {} is still running", s.getName(), s.getLastTaskId());
            repository.save(s);
            return;
        }
        if (Duration.between(due, now.toLocalDateTime()).compareTo(MISFIRE_GRACE) > 0) {
            log.info("schedule {} missed its run at {}", s.getName(), due);
            s.started(s.getLastRun(), s.getLastTaskId(), MISSED);
            repository.save(s);
            return;
        }
        McpTaskSpec spec = codec.spec(s.getSpecJson());
        try {
            Map<String, Object> view = taskService.run(spec.instruction(), s.getChatId(), spec.client(), Duration.ZERO,
                    spec.options(), null, null);
            s.started(now.toLocalDateTime(), String.valueOf(view.get("task_id")), String.valueOf(view.get("status")));
            repository.save(s);
            if (!unfinished(s.getLastStatus())) {
                finished(s, view);
            }
        } catch (AgentException e) {
            s.started(now.toLocalDateTime(), null, NOT_STARTED);
            repository.save(s);
            notifier.notify(s.getChatId(), "⏰ 예약 작업 " + s.getName() + ": 시작하지 못함 (" + e.code().name() + ") "
                    + e.getMessage(), null);
        }
    }

    /** 끝난 실행: 상태를 기록하고 notify에 따라 알린다. */
    private void finished(Schedule s, Map<String, Object> view) {
        String status = String.valueOf(view.get("status"));
        s.setLastStatus(status);
        repository.save(s);
        String result = view.get("result") == null ? "" : String.valueOf(view.get("result"));
        boolean stopWhenMissed = codec.spec(s.getSpecJson()).stopWhen() != null
                && !result.contains(McpTask.STOP_WHEN_MATCHED);
        if (ALWAYS.equals(s.getNotify()) || !"completed".equals(status) || stopWhenMissed) {
            notifier.notify(s.getChatId(), noticeText(s.getName(), view), null);
        }
    }

    /** 알림 글. 예: "⏰ 예약 작업 backup-check: 실패 (COMMAND_FAILED) 명령이 실패해 멈췄습니다…" + 결과 앞부분 + task id */
    static String noticeText(String name, Map<String, Object> view) {
        String status = String.valueOf(view.get("status"));
        StringBuilder b = new StringBuilder("⏰ 예약 작업 ").append(name).append(": ").append(switch (status) {
            case "completed" -> "완료";
            case "failed" -> "실패";
            case "cancelled" -> "취소됨";
            default -> status;
        });
        if (view.get("error") instanceof Map<?, ?> error) {
            b.append(" (").append(error.get("code")).append(") ").append(error.get("message"));
        }
        Object result = view.get("result");
        if (result != null && !String.valueOf(result).isBlank()) {
            String r = String.valueOf(result).strip();
            b.append('\n').append(r.length() <= MAX_RESULT_CHARS ? r : r.substring(0, MAX_RESULT_CHARS) + "…");
        }
        return b.append("\n(task ").append(view.get("task_id")).append(')').toString();
    }

    private Map<String, Object> view(Schedule s) {
        McpTaskSpec spec = codec.spec(s.getSpecJson());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", s.getName());
        m.put("cron", s.getCron());
        m.put("enabled", s.isEnabled());
        m.put("notify", s.getNotify());
        m.put("chat_id", s.getChatId());
        m.put("next_run_at", iso(s.getNextRun()));
        m.put("last_run_at", iso(s.getLastRun()));
        m.put("last_status", s.getLastStatus());
        m.put("last_task_id", s.getLastTaskId());
        if (spec.instruction() != null) {
            String i = spec.instruction();
            m.put("instruction", i.length() <= 200 ? i : i.substring(0, 200) + "…");
        }
        m.put("client", spec.client());
        m.put("server", spec.server());
        m.put("commands", spec.commands());
        return m;
    }

    /** 5필드 cron(분 시 일 월 요일)이나 @hourly·@daily·@weekly·@monthly. 서버 시간대로 계산한다. */
    static CronExpression cronOf(String cron) {
        boolean macro = cron.startsWith("@");
        if (macro ? !MACROS.contains(cron) : cron.split(" ").length != 5) {
            throw invalid("cron은 5필드(분 시 일 월 요일, 예: \"0 9 * * 1-5\")나 @hourly·@daily·@weekly·@monthly입니다");
        }
        try {
            return CronExpression.parse(macro ? cron : "0 " + cron);
        } catch (IllegalArgumentException e) {
            throw invalid("cron이 올바르지 않습니다: " + e.getMessage());
        }
    }

    private static LocalDateTime next(CronExpression cron, OffsetDateTime now) {
        var next = cron.next(now.atZoneSameInstant(TimeProvider.ZONE));
        return next == null ? null : next.toLocalDateTime();
    }

    private static boolean unfinished(String status) {
        return McpTaskStatus.parse(status).map(st -> !st.isFinal()).orElse(false);
    }

    private static String iso(LocalDateTime at) {
        return at == null ? null : at.atZone(TimeProvider.ZONE).toOffsetDateTime().toString();
    }

    private static AgentException invalid(String message) {
        return new AgentException(ErrorCode.INVALID_ARGUMENT, message);
    }
}
