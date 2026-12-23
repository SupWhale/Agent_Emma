package com.personalagent.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.entity.ChatMessage;
import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.chat.service.ChatService;
import com.personalagent.chat.support.MessageJsonCodec;
import com.personalagent.common.exception.AgentException;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.orchestrator.dto.ToolFilter;
import com.personalagent.orchestrator.service.OrchestratorService;
import com.personalagent.orchestrator.service.RecoveryRunner;
import com.personalagent.orchestrator.service.SessionToolsResolver;
import com.personalagent.redis.repository.OrchestratorRepository;
import com.personalagent.redis.repository.WorkerCallRepository;
import com.personalagent.redis.support.RedisKeys;

/** 21.3 Worker 시나리오 (K1~K4). */
class WorkerScenarioTest extends IntegrationTestSupport {

    @Autowired
    OrchestratorService orchestratorService;
    @Autowired
    ChatService chatService;
    @Autowired
    ChatMessageRepository chatMessageRepository;
    @Autowired
    MessageJsonCodec codec;
    @Autowired
    WorkerCallRepository workerCallRepository;
    @Autowired
    OrchestratorRepository orchestratorRepository;
    @Autowired
    RecoveryRunner recoveryRunner;
    @Autowired
    SessionToolsResolver toolsResolver;

    SessionContext ctx;

    @BeforeEach
    void setUp() {
        orchestratorRepository.ensureExists();
        Long chatId = chatService.create("owner").getPid();
        ctx = new SessionContext("session-" + chatId, chatId, "owner", "main", "local");
    }

    @Test
    void K1_Worker가_도구_1회_후_텍스트를_반환하면_메인_TOOL_결과로_저장() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_file", "{\"task\":\"루트 목록 확인\"}")))
                .reply(ModelReply.toolCalls(new ToolCallRequest("w1", "file_list", "{}")))
                .reply(ModelReply.text("워커 완료: 파일 없음"))
                .reply(ModelReply.text("최종 답변"));

        assertThat(orchestratorService.handle(ctx, "파일 정리해줘")).isEqualTo("최종 답변");

        List<ChatMessage> saved = saved();
        assertThat(saved).extracting(ChatMessage::getRole)
                .containsExactly(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT);
        AgentMessage tool = decode(saved.get(2));
        assertThat(tool.toolName()).isEqualTo("worker_file");
        assertThat(tool.result()).isEqualTo("워커 완료: 파일 없음");
        assertThat(saved.get(2).getSenderId()).isEqualTo("worker_file");

        Map<String, String> call = onlyWorkerCall();
        assertThat(call).containsEntry("status", "DONE")
                .containsEntry("worker_id", "worker_file")
                .containsEntry("job", "루트 목록 확인")
                .containsEntry("session_id", ctx.sessionId());
        assertThat(orchestratorRepository.getRunningCallIds()).isEmpty();

        // Worker는 자기 프롬프트와 허용된 도구만 받는다
        var workerInvocation = fakeModel.invocations().get(1);
        assertThat(workerInvocation.history()).extracting(AgentMessage::text).containsExactly("루트 목록 확인");
        assertThat(workerInvocation.tools()).extracting(d -> d.name())
                .containsExactly("file_list", "file_read", "file_write", "file_edit");
    }

    @Test
    void K2_Worker_타임아웃이면_WORKER_FAILED와_worker_call_FAILED() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_test", "{\"task\":\"오래 걸리는 일\"}")))
                .reply(() -> {
                    try {
                        Thread.sleep(Duration.ofSeconds(5));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return ModelReply.text("너무 늦음");
                })
                .reply(ModelReply.text("워커가 실패했습니다"));

        assertThat(orchestratorService.handle(ctx, "시켜줘")).isEqualTo("워커가 실패했습니다");

        AgentMessage tool = decode(saved().get(2));
        assertThat(tool.result()).contains("\"error\":\"WORKER_FAILED\"").contains("실행 시간 초과");
        assertThat(onlyWorkerCall()).containsEntry("status", "FAILED").containsEntry("error_message", "TIMEOUT");
        assertThat(orchestratorRepository.getRunningCallIds()).isEmpty();
    }

    @Test
    void K3_Worker가_worker_도구를_호출하면_UNKNOWN_TOOL() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_test", "{\"task\":\"위임\"}")))
                .reply(ModelReply.toolCalls(new ToolCallRequest("w1", "worker_file", "{\"task\":\"재위임\"}")))
                .reply(ModelReply.text("재위임 불가"))
                .reply(ModelReply.text("끝"));

        orchestratorService.handle(ctx, "해줘");

        List<AgentMessage> workerSecondHistory = fakeModel.invocations().get(2).history();
        AgentMessage innerTool = workerSecondHistory.getLast();
        assertThat(innerTool.role()).isEqualTo(Role.TOOL);
        assertThat(innerTool.result()).contains("\"error\":\"UNKNOWN_TOOL\"");
        assertThat(decode(saved().get(2)).result()).isEqualTo("재위임 불가");
    }

    @Test
    void Worker는_허용되지_않은_도구를_쓸_수_없음() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_test", "{\"task\":\"t\"}")))
                .reply(ModelReply.toolCalls(new ToolCallRequest("w1", "file_list", "{}")))
                .reply(ModelReply.text("불가"))
                .reply(ModelReply.text("끝"));

        orchestratorService.handle(ctx, "해줘");

        assertThat(fakeModel.invocations().get(2).history().getLast().result()).contains("UNKNOWN_TOOL");
    }

    @Test
    void task가_없으면_INVALID_ARGUMENTS() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_file", "{}")))
                .reply(ModelReply.text("끝"));

        orchestratorService.handle(ctx, "해줘");

        assertThat(decode(saved().get(2)).result()).contains("INVALID_ARGUMENTS");
        assertThat(redis.keys("agent:worker_call:*")).isEmpty();
    }

    @Test
    void W1_context는_자식의_첫_메시지에_붙음() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_file",
                        "{\"task\":\"a.txt 고쳐\",\"context\":\"a.txt는 UTF-8, 3줄\"}")))
                .reply(ModelReply.text("고침"))
                .reply(ModelReply.text("끝"));

        orchestratorService.handle(ctx, "해줘");

        assertThat(fakeModel.invocations().get(1).history()).extracting(AgentMessage::text)
                .containsExactly("a.txt 고쳐\n\n[상위 에이전트가 준 정보]\na.txt는 UTF-8, 3줄");
    }

    @Test
    void W1_tasks는_차례로_실행하고_번호_붙인_결과() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_file",
                        "{\"tasks\":[\"a 확인\",\"b 확인\"],\"context\":\"공통\"}")))
                .reply(ModelReply.text("a 결과"))
                .reply(ModelReply.text("b 결과"))
                .reply(ModelReply.text("끝"));

        orchestratorService.handle(ctx, "해줘");

        assertThat(fakeModel.invocations().get(1).history().getFirst().text()).startsWith("a 확인\n\n[상위");
        assertThat(fakeModel.invocations().get(2).history().getFirst().text()).startsWith("b 확인\n\n[상위");
        assertThat(decode(saved().get(2)).result()).isEqualTo("[1/2] a 결과\n\n[2/2] b 결과");
    }

    @Test
    void W1_task와_tasks를_함께_주거나_tasks가_6개면_INVALID_ARGUMENTS() {
        fakeModel.reply(ModelReply.toolCalls(
                        new ToolCallRequest("m1", "worker_file", "{\"task\":\"a\",\"tasks\":[\"b\"]}"),
                        new ToolCallRequest("m2", "worker_file", "{\"tasks\":[\"1\",\"2\",\"3\",\"4\",\"5\",\"6\"]}"),
                        new ToolCallRequest("m3", "worker_file", "{\"tasks\":[\"a\",\" \"]}")))
                .reply(ModelReply.text("끝"));

        orchestratorService.handle(ctx, "해줘");

        List<ChatMessage> saved = saved();
        assertThat(saved.subList(2, 5)).allSatisfy(m -> assertThat(decode(m).result()).contains("INVALID_ARGUMENTS"));
        assertThat(redis.keys("agent:worker_call:*")).isEmpty();
    }

    @Test
    void T1_도구_필터면_정의가_걸러지고_걸러진_worker와_worker_안의_도구는_UNKNOWN_TOOL() {
        SessionContext filtered = new SessionContext(ctx.sessionId(), ctx.chatId(), "owner", "main", "local", null,
                new ToolFilter(List.of("worker_file", "file_read")));
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_test", "{\"task\":\"t\"}"),
                        new ToolCallRequest("m2", "worker_file", "{\"task\":\"고쳐\"}")))
                .reply(ModelReply.toolCalls(new ToolCallRequest("w1", "file_write", "{\"path\":\"a\",\"content\":\"x\"}")))
                .reply(ModelReply.text("쓰기 도구 없음"))
                .reply(ModelReply.text("끝"));

        orchestratorService.handle(filtered, "해줘");

        assertThat(fakeModel.invocations().get(0).tools()).extracting(d -> d.name())
                .containsExactlyInAnyOrder("worker_file", "file_read");
        assertThat(decode(saved().get(2)).result()).contains("UNKNOWN_TOOL");
        var worker = fakeModel.invocations().get(1);
        assertThat(worker.tools()).extracting(d -> d.name()).containsExactly("file_read");
        assertThat(fakeModel.invocations().get(2).history().getLast().result()).contains("UNKNOWN_TOOL");
        assertThat(decode(saved().get(3)).result()).isEqualTo("쓰기 도구 없음");
    }

    @Test
    void T1_tools_항목은_묶음_패턴_이름으로_펼치고_맞지_않으면_INVALID_ARGUMENT() {
        Map<String, List<String>> sets = Map.of("read-only", List.of("file_list", "file_read"));

        ToolFilter filter = toolsResolver.toolFilter(List.of("read-only", "worker_*", "ssh_exec"), sets);

        assertThat(filter.patterns()).containsExactly("file_list", "file_read", "worker_*", "ssh_exec");
        assertThat(filter.allows("worker_file")).isTrue();
        assertThat(filter.allows("file_write")).isFalse();
        assertThatThrownBy(() -> toolsResolver.toolFilter(List.of("file_read", "nope_*"), sets))
                .isInstanceOf(AgentException.class)
                .hasMessageContaining("'nope_*'").hasMessageContaining("묶음: read-only").hasMessageContaining("file_write");
    }

    @Test
    void K4_workers_id에_남은_call_id는_복구시_FAILED_처리() {
        workerCallRepository.start("old-call", "worker_file", "old-session", "중단된 작업");
        orchestratorRepository.addCallId("old-call");
        orchestratorRepository.addCallId("gone-call");   // worker_call 키가 이미 만료된 경우

        recoveryRunner.recover();

        assertThat(workerCallRepository.find("old-call"))
                .containsEntry("status", "FAILED")
                .containsEntry("error_message", "서버 재시작으로 중단");
        assertThat(redis.getExpire(RedisKeys.workerCall("old-call"))).isPositive();
        assertThat(redis.hasKey(RedisKeys.workerCall("gone-call"))).isFalse();
        assertThat(orchestratorRepository.getRunningCallIds()).isEmpty();
    }

    private Map<String, String> onlyWorkerCall() {
        Set<String> keys = redis.keys("agent:worker_call:*");
        assertThat(keys).hasSize(1);
        String callId = keys.iterator().next().substring("agent:worker_call:".length());
        return workerCallRepository.find(callId);
    }

    private List<ChatMessage> saved() {
        return chatMessageRepository.findByMpidOrderBySeqAsc(ctx.chatId());
    }

    private AgentMessage decode(ChatMessage m) {
        return codec.decode(m.getRole(), m.getJsonText());
    }
}
