package com.personalagent.mcp.service;

import static com.personalagent.mcp.McpTestClient.args;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.entity.ChatMessage;
import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.chat.repository.ChatRepository;
import com.personalagent.chat.support.MessageJsonCodec;
import com.personalagent.mcp.McpServerIntegrationTest;
import com.personalagent.mcp.McpTestClient;
import com.personalagent.mcp.entity.Schedule;
import com.personalagent.mcp.repository.ScheduleRepository;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;

import tools.jackson.databind.JsonNode;

/** 예약 작업과 run_task의 server (docs/design/background-schedule-design.md 3장, J1~J5). */
class McpScheduleIntegrationTest extends IntegrationTestSupport {

    /** 1월 1일 03:00에만 도는 예약: 실제 시각으로는 테스트 중에 오지 않으므로 tick(now)로 직접 돌린다. */
    static final String YEARLY = "0 3 1 1 *";

    @LocalServerPort
    int port;
    @Autowired
    ScheduleService scheduleService;
    @Autowired
    ScheduleRepository scheduleRepository;
    @Autowired
    ChatRepository chatRepository;
    @Autowired
    ChatMessageRepository chatMessageRepository;
    @Autowired
    MessageJsonCodec codec;

    McpTestClient mcp;

    @BeforeEach
    void client() {
        mcp = new McpTestClient(port, McpServerIntegrationTest.TOKEN);
        scheduleRepository.deleteAll();
    }

    @Test
    void J1_입력_검사와_등록_목록_변경_삭제() throws Exception {
        assertThat(code(mcp.error("schedule_task", args("name", "Bad Name", "cron", "0 9 * * *", "instruction", "x"))))
                .isEqualTo("INVALID_ARGUMENT");
        assertThat(mcp.error("schedule_task", args("name", "a", "cron", "0 9 * *", "instruction", "x"))
                .get("message").asString()).contains("5필드");
        assertThat(mcp.error("schedule_task", args("name", "a", "cron", "0 25 * * *", "instruction", "x"))
                .get("message").asString()).contains("cron이 올바르지 않습니다");
        assertThat(mcp.error("schedule_task", args("name", "a", "cron", "@daily", "commands", List.of("df -h")))
                .get("message").asString()).contains("client(list_clients의 name)나 server");
        assertThat(mcp.error("schedule_task", args("name", "a", "cron", "@daily", "commands", List.of("df -h"),
                "server", "nope")).get("message").asString()).contains("home-server");
        assertThat(mcp.error("schedule_task", args("name", "a", "cron", "@daily", "commands", List.of("df -h"),
                "server", "home-server", "client", "PC1")).get("message").asString()).contains("함께 쓸 수 없습니다");
        assertThat(mcp.error("schedule_task", args("name", "a", "cron", "@daily", "instruction", "x",
                "notify", "never")).get("message").asString()).contains("notify");

        JsonNode saved = mcp.ok("schedule_task", args("name", "disk-check", "cron", "0  9 * * 1-5",
                "server", "home-server", "commands", List.of("df -h")));
        assertThat(saved.get("cron").asString()).isEqualTo("0 9 * * 1-5");
        assertThat(saved.get("notify").asString()).isEqualTo("problems");
        assertThat(saved.get("enabled").asBoolean()).isTrue();
        assertThat(OffsetDateTime.parse(saved.get("next_run_at").asString())).isAfter(OffsetDateTime.now());
        long chatId = saved.get("chat_id").asLong();
        assertThat(chatRepository.findById(chatId)).hasValueSatisfying(c -> {
            assertThat(c.getTitle()).isEqualTo("[예약] disk-check");
            assertThat(c.getClientType()).isEqualTo("mcp");
        });

        JsonNode changed = mcp.ok("schedule_task", args("name", "disk-check", "cron", "@daily",
                "instruction", "디스크 요약", "enabled", false));
        assertThat(changed.get("chat_id").asLong()).isEqualTo(chatId);
        assertThat(changed.get("notify").asString()).isEqualTo("always");
        JsonNode listed = mcp.ok("list_schedules", args()).get("schedules");
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).get("instruction").asString()).isEqualTo("디스크 요약");
        assertThat(listed.get(0).get("enabled").asBoolean()).isFalse();

        assertThat(mcp.ok("delete_schedule", args("name", "disk-check")).get("deleted").asString()).isEqualTo("disk-check");
        assertThat(mcp.ok("list_schedules", args()).get("schedules")).isEmpty();
        assertThat(code(mcp.error("delete_schedule", args("name", "disk-check")))).isEqualTo("INVALID_ARGUMENT");
    }

    @Test
    void J2_J3_때가_되면_실행하고_always면_알림_10분_넘게_늦으면_missed_직전_실행_중이면_건너뜀() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        fakeModel.reply(() -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ModelReply.text("오늘 로그 요약: 오류 없음");
        });
        JsonNode saved = mcp.ok("schedule_task", args("name", "log-summary", "cron", YEARLY, "instruction", "로그 요약해줘"));
        OffsetDateTime due = OffsetDateTime.parse(saved.get("next_run_at").asString());
        long chatId = saved.get("chat_id").asLong();

        scheduleService.tick(due.plusMinutes(1));
        Schedule running = schedule("log-summary");
        assertThat(running.getLastTaskId()).isNotNull();
        assertThat(running.getNextRun()).isAfter(due.toLocalDateTime());

        // 다음 시각이 되었지만 직전 실행이 끝나지 않았으면 건너뛴다
        scheduleService.tick(OffsetDateTime.parse(iso(running.getNextRun())).plusMinutes(1));
        assertThat(schedule("log-summary").getLastTaskId()).isEqualTo(running.getLastTaskId());

        release.countDown();
        awaitStatus("log-summary", "completed", due);
        List<ChatMessage> messages = chatMessageRepository.findByMpidOrderBySeqAsc(chatId);
        assertThat(messages.getFirst().getRole()).isEqualTo(Role.USER);
        String notice = noticeTexts(chatId).getLast();
        assertThat(notice).startsWith("⏰ 예약 작업 log-summary: 완료\n오늘 로그 요약: 오류 없음\n(task ");
        assertThat(fakeModel.invocations()).hasSize(1);

        // 서버가 꺼져 있어 10분 넘게 늦으면 실행하지 않는다
        Schedule s = schedule("log-summary");
        scheduleService.tick(OffsetDateTime.parse(iso(s.getNextRun())).plusMinutes(11));
        assertThat(schedule("log-summary").getLastStatus()).isEqualTo("missed");
        assertThat(fakeModel.invocations()).hasSize(1);
    }

    @Test
    void J3_problems면_성공은_조용하고_stop_when이_맞지_않거나_실패하면_알림() throws Exception {
        fakeModel.reply(ModelReply.text("이상 없음")).reply(ModelReply.text("이상 없음"));
        JsonNode quiet = mcp.ok("schedule_task", args("name", "quiet", "cron", YEARLY, "instruction", "점검",
                "notify", "problems"));
        JsonNode marker = mcp.ok("schedule_task", args("name", "marker", "cron", YEARLY, "instruction", "점검",
                "notify", "problems", "stop_when", "^ALL_OK"));
        OffsetDateTime due = OffsetDateTime.parse(quiet.get("next_run_at").asString());

        scheduleService.tick(due.plusMinutes(1));
        awaitStatus("quiet", "completed", due);
        awaitStatus("marker", "completed", due);
        assertThat(noticeTexts(quiet.get("chat_id").asLong())).isEmpty();
        assertThat(noticeTexts(marker.get("chat_id").asLong())).singleElement()
                .satisfies(t -> assertThat(t).startsWith("⏰ 예약 작업 marker: 완료\n이상 없음"));
    }

    @Test
    void J3_J5_server의_commands는_ssh_exec로_실행되고_실패하면_problems_알림() throws Exception {
        JsonNode saved = mcp.ok("schedule_task", args("name", "backup", "cron", YEARLY, "server", "home-server",
                "commands", List.of("ls /backup"), "stop_when", "^BACKUP_OK"));
        OffsetDateTime due = OffsetDateTime.parse(saved.get("next_run_at").asString());

        scheduleService.tick(due.plusMinutes(1));
        awaitStatus("backup", "failed", due);
        JsonNode task = mcp.ok("get_task", args("task_id", schedule("backup").getLastTaskId(), "wait_seconds", 0));
        JsonNode call = task.get("tool_calls").get(0);
        assertThat(call.get("name").asString()).isEqualTo("ssh_exec");
        assertThat(call.get("cmd").asString()).isEqualTo("#1");
        assertThat(call.get("approval").asString()).isEqualTo("commands와 일치");
        assertThat(task.get("error").get("code").asString()).isEqualTo("COMMAND_FAILED");
        assertThat(noticeTexts(saved.get("chat_id").asLong())).singleElement()
                .satisfies(t -> assertThat(t).startsWith("⏰ 예약 작업 backup: 실패 (COMMAND_FAILED)"));
        assertThat(fakeModel.invocations()).isEmpty();

        // run_task도 같은 server를 쓴다
        JsonNode run = mcp.ok("run_task", args("server", "home-server", "commands", List.of("uptime"),
                "wait_seconds", 10));
        assertThat(run.get("tool_calls").get(0).get("name").asString()).isEqualTo("ssh_exec");
        assertThat(code(mcp.error("run_task", args("server", "home-server", "instruction", "x"))))
                .isEqualTo("INVALID_ARGUMENT");
    }

    @Test
    void J4_예약_작업의_위험_도구는_미리_승인되지_않았으면_기다리지_않고_거절() throws Exception {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_danger", "{\"path\":\"a\"}")))
                .reply(ModelReply.text("승인할 사람이 없어 하지 못했습니다"));
        JsonNode saved = mcp.ok("schedule_task", args("name", "danger", "cron", YEARLY, "instruction", "위험한 일"));
        OffsetDateTime due = OffsetDateTime.parse(saved.get("next_run_at").asString());

        long start = System.nanoTime();
        scheduleService.tick(due.plusMinutes(1));
        awaitStatus("danger", "completed", due);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));   // 승인 대기 2초 없이
        assertThat(fakeTool("fake_danger").calls()).isEmpty();
        assertThat(fakeModel.invocations().get(1).history().getLast().result())
                .contains("REJECTED").contains("예약 작업이라 승인할 사람이 없어");
    }

    private Schedule schedule(String name) {
        return scheduleRepository.findAll().stream().filter(s -> s.getName().equals(name)).findFirst().orElseThrow();
    }

    /** 실행이 끝날 때까지 tick으로 확인한다 (due는 그 예약이 실행되지 않을 시각). */
    private void awaitStatus(String name, String status, OffsetDateTime due) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            scheduleService.tick(due);
            if (status.equals(schedule(name).getLastStatus())) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError(name + " 상태가 " + status + "가 되지 않았습니다: " + schedule(name).getLastStatus());
    }

    private List<String> noticeTexts(long chatId) {
        return chatMessageRepository.findByMpidOrderBySeqAsc(chatId).stream()
                .filter(m -> m.getRole() == Role.NOTICE)
                .map(m -> codec.decode(m.getRole(), m.getJsonText()).text()).toList();
    }

    private static String iso(java.time.LocalDateTime at) {
        return at.atZone(com.personalagent.common.support.TimeProvider.ZONE).toOffsetDateTime().toString();
    }

    private static String code(JsonNode error) {
        return error.get("code").asString();
    }
}
