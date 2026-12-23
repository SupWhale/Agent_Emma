package com.personalagent.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.entity.ChatMessage;
import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.chat.service.ChatService;
import com.personalagent.chat.service.MessageService;
import com.personalagent.chat.support.MessageJsonCodec;
import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.ModelReply;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.orchestrator.support.ChangeClaimDetector;

/** 21.3 루프 시나리오 (L1~L6). */
class AgentLoopScenarioTest extends IntegrationTestSupport {

    @Autowired
    OrchestratorService orchestratorService;
    @Autowired
    ChatService chatService;
    @Autowired
    MessageService messageService;
    @Autowired
    ChatMessageRepository chatMessageRepository;
    @Autowired
    MessageJsonCodec codec;

    SessionContext ctx;

    @BeforeEach
    void setUp() {
        Long chatId = chatService.create("owner").getPid();
        ctx = new SessionContext("session-" + chatId, chatId, "owner", "main", "local");
    }

    @Test
    void L1_텍스트만_반환하면_USER_ASSISTANT_2건_저장() {
        fakeModel.reply(ModelReply.text("안녕하세요"));

        String reply = orchestratorService.handle(ctx, "안녕");

        assertThat(reply).isEqualTo("안녕하세요");
        List<ChatMessage> saved = saved();
        assertThat(saved).extracting(ChatMessage::getRole).containsExactly(Role.USER, Role.ASSISTANT);
        assertThat(saved).extracting(ChatMessage::getSenderId).containsExactly("owner", "main");
        assertThat(decode(saved.get(1)).text()).isEqualTo("안녕하세요");
    }

    @Test
    void L2_도구_호출_1건_후_텍스트면_seq_1부터_4까지_순서대로_저장() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_tool", "{\"x\":1}")))
                .reply(ModelReply.text("완료"));

        assertThat(orchestratorService.handle(ctx, "해줘")).isEqualTo("완료");

        List<ChatMessage> saved = saved();
        assertThat(saved).extracting(ChatMessage::getSeq).containsExactly(1, 2, 3, 4);
        assertThat(saved).extracting(ChatMessage::getRole)
                .containsExactly(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT);
        assertThat(saved.get(2).getSenderId()).isEqualTo("fake_tool");
        AgentMessage tool = decode(saved.get(2));
        assertThat(tool.toolCallId()).isEqualTo("c1");
        assertThat(tool.result()).isEqualTo("ok:{\"x\":1}");
        assertThat(decode(saved.get(1)).toolCalls()).containsExactly(new ToolCallRequest("c1", "fake_tool", "{\"x\":1}"));
    }

    @Test
    void L3_한_응답에_도구_호출_2건이면_순서대로_저장하고_다음_호출에_모두_포함() {
        fakeModel.reply(ModelReply.toolCalls(
                        new ToolCallRequest("c1", "fake_tool", "{\"n\":1}"),
                        new ToolCallRequest("c2", "fake_tool", "{\"n\":2}")))
                .reply(ModelReply.text("끝"));

        orchestratorService.handle(ctx, "두 번 실행");

        List<AgentMessage> tools = saved().stream().filter(m -> m.getRole() == Role.TOOL).map(this::decode).toList();
        assertThat(tools).extracting(AgentMessage::toolCallId).containsExactly("c1", "c2");

        List<AgentMessage> secondHistory = fakeModel.invocations().get(1).history();
        assertThat(secondHistory).filteredOn(m -> m.role() == Role.TOOL)
                .extracting(AgentMessage::toolCallId).containsExactly("c1", "c2");
        assertThat(fakeTool("fake_tool").calls()).hasSize(2);
    }

    @Test
    void L4_잘못된_arguments면_INVALID_ARGUMENTS_후_루프_계속() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_tool", "{bad json")))
                .reply(ModelReply.text("인자를 고쳐야겠네요"));

        assertThat(orchestratorService.handle(ctx, "실행")).isEqualTo("인자를 고쳐야겠네요");

        AgentMessage tool = decode(saved().get(2));
        assertThat(tool.result()).contains("\"error\":\"INVALID_ARGUMENTS\"");
        assertThat(decode(saved().get(1)).toolCalls().getFirst().argumentsJson()).isEqualTo("{bad json");
        assertThat(fakeTool("fake_tool").calls()).isEmpty();
    }

    @Test
    void L5_계속_도구만_호출하면_LOOP_LIMIT이고_모든_tool_call에_TOOL_응답_존재() {
        fakeModel.otherwise(() -> ModelReply.toolCalls(new ToolCallRequest(null, "fake_tool", "{}")));

        assertThatThrownBy(() -> orchestratorService.handle(ctx, "무한 반복"))
                .isInstanceOf(AgentException.class)
                .extracting(e -> ((AgentException) e).code())
                .isEqualTo(ErrorCode.LOOP_LIMIT);

        List<AgentMessage> messages = saved().stream().map(this::decode).toList();
        Set<String> callIds = messages.stream().filter(m -> m.role() == Role.ASSISTANT)
                .flatMap(m -> m.toolCalls().stream()).map(ToolCallRequest::id).collect(Collectors.toSet());
        Set<String> answered = messages.stream().filter(m -> m.role() == Role.TOOL)
                .map(AgentMessage::toolCallId).collect(Collectors.toSet());
        assertThat(callIds).hasSize(10).allMatch(id -> id.startsWith("call_"));
        assertThat(answered).isEqualTo(callIds);
        assertThat(messages).hasSize(1 + 10 * 2);
    }

    @Test
    void L6_마지막_ASSISTANT의_tool_call_중_누락된_것에_INTERRUPTED_저장() {
        Long chatId = ctx.chatId();
        messageService.append(chatId, AgentMessage.user("두 개 실행"), "owner");
        messageService.append(chatId, AgentMessage.assistant(null, List.of(
                new ToolCallRequest("c1", "fake_tool", "{}"),
                new ToolCallRequest("c2", "fake_danger", "{}"))), "main");
        messageService.append(chatId, AgentMessage.tool("c1", "fake_tool", "ok"), "fake_tool");

        List<AgentMessage> history = messageService.loadHistory(chatId);

        assertThat(history).hasSize(4);
        AgentMessage repaired = history.getLast();
        assertThat(repaired.role()).isEqualTo(Role.TOOL);
        assertThat(repaired.toolCallId()).isEqualTo("c2");
        assertThat(repaired.toolName()).isEqualTo("fake_danger");
        assertThat(repaired.result()).contains("\"error\":\"INTERRUPTED\"");

        List<ChatMessage> saved = saved();
        assertThat(saved).hasSize(4);
        assertThat(saved.getLast().getSeq()).isEqualTo(4);
        assertThat(saved.getLast().getSenderId()).isEqualTo("fake_danger");

        // 다시 조회해도 중복 보정하지 않는다
        assertThat(messageService.loadHistory(chatId)).hasSize(4);
    }

    @Test
    void L8_위험_작업이_거절되면_나머지_호출은_건너뛰고_도구_없이_보고() {
        // WebSocket 연결이 없는 세션이라 위험 도구(fake_danger)는 승인 요청 없이 거절된다
        fakeModel.reply(ModelReply.toolCalls(
                        new ToolCallRequest("c1", "fake_danger", "{}"),
                        new ToolCallRequest("c2", "fake_tool", "{}")))
                .reply(ModelReply.toolCalls(new ToolCallRequest("c3", "fake_tool", "{}")));   // 우회 시도

        String reply = orchestratorService.handle(ctx, "위험한 일 해줘");

        assertThat(reply).isEqualTo(AgentLoop.REJECTED_FALLBACK);    // 도구 호출만 내면 대신하는 답
        assertThat(fakeModel.invocations()).hasSize(2);
        assertThat(fakeModel.invocations().get(1).tools()).isEmpty();  // 거절 뒤에는 도구를 주지 않음
        assertThat(fakeTool("fake_tool").calls()).isEmpty();           // 같은 응답의 나머지·우회 호출 모두 미실행
        List<AgentMessage> tools = saved().stream().filter(m -> m.getRole() == Role.TOOL).map(this::decode).toList();
        assertThat(tools).extracting(AgentMessage::toolCallId).containsExactly("c1", "c2");
        assertThat(tools.get(0).result()).contains("REJECTED");
        assertThat(tools.get(1).result()).contains("SKIPPED");
        AgentMessage last = decode(saved().getLast());
        assertThat(last.role()).isEqualTo(Role.ASSISTANT);
        assertThat(last.toolCalls()).isEmpty();                        // 실행하지 않을 tool_call은 저장하지 않음
    }

    @Test
    void 거절_뒤_모델이_텍스트로_답하면_그대로_보고() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("c1", "fake_danger", "{}")))
                .reply(ModelReply.text("승인이 필요해 실행하지 못했습니다"));

        assertThat(orchestratorService.handle(ctx, "위험한 일 해줘")).isEqualTo("승인이 필요해 실행하지 못했습니다");
        assertThat(fakeModel.invocations().get(1).tools()).isEmpty();
    }

    @Test
    void L9_변경_도구_없이_수정했다고_답하면_저장하지_않고_한_번_되물음() {
        fakeModel.reply(ModelReply.text("calc.py의 분모를 income으로 수정했습니다."))
                .reply(ModelReply.text("확인해 보니 실제로는 파일을 수정하지 않았습니다. 수정하려면 승인이 필요합니다."));

        String reply = orchestratorService.handle(ctx, "버그 고쳐줘");

        assertThat(reply).startsWith("확인해 보니 실제로는");
        assertThat(fakeModel.invocations()).hasSize(2);
        List<AgentMessage> secondInput = fakeModel.invocations().get(1).history();
        assertThat(secondInput.getLast().role()).isEqualTo(Role.USER);
        assertThat(secondInput.getLast().text()).isEqualTo(ChangeClaimDetector.NUDGE);
        // 거짓 완료 보고와 되묻는 메시지는 대화 기록에 남기지 않음
        assertThat(saved()).map(this::decode).extracting(AgentMessage::text)
                .containsExactly("버그 고쳐줘", "확인해 보니 실제로는 파일을 수정하지 않았습니다. 수정하려면 승인이 필요합니다.");
    }

    @Test
    void 사용자에게_진행_여부를_묻는_답은_되묻지_않고_그대로_전달() {
        fakeModel.reply(ModelReply.text("README에 설치 방법을 추가했으면 하는데, 진행할까요?"))
                .reply(ModelReply.toolCalls(new ToolCallRequest("x1", "fake_danger", "{}")));

        assertThat(orchestratorService.handle(ctx, "README 좀 봐줘"))
                .isEqualTo("README에 설치 방법을 추가했으면 하는데, 진행할까요?");
        assertThat(fakeModel.invocations()).hasSize(1);
    }

    @Test
    void L10_실제로_변경_도구가_성공했으면_되묻지_않음() {
        fakeModel.reply(ModelReply.toolCalls(new ToolCallRequest("m1", "worker_test", "{\"task\":\"수정\"}")))
                .reply(ModelReply.text("worker 완료"))
                .reply(ModelReply.text("수정했습니다"));

        assertThat(orchestratorService.handle(ctx, "고쳐줘")).isEqualTo("수정했습니다");
        assertThat(fakeModel.invocations()).hasSize(3);
    }

    @Test
    void L11_되묻기는_한_번만() {
        fakeModel.reply(ModelReply.text("수정했습니다")).reply(ModelReply.text("네, 수정했습니다"));

        assertThat(orchestratorService.handle(ctx, "고쳐줘")).isEqualTo("네, 수정했습니다");
        assertThat(fakeModel.invocations()).hasSize(2);
    }

    @Test
    void L7_긴_이력은_모델에는_줄여서_보내고_DB_원본은_유지() {
        Long chatId = ctx.chatId();
        for (int i = 0; i < 12; i++) {                   // 도구 결과 8000자짜리 대화 12개 ≈ 29000토큰
            String id = "old" + i;
            messageService.append(chatId, AgentMessage.user("이전 질문 " + i), "owner");
            messageService.append(chatId, AgentMessage.assistant(null,
                    List.of(new ToolCallRequest(id, "fake_tool", "{}"))), "main");
            messageService.append(chatId, AgentMessage.tool(id, "fake_tool", "y".repeat(8000)), "fake_tool");
            messageService.append(chatId, AgentMessage.assistant("이전 답 " + i, List.of()), "main");
        }
        fakeModel.reply(ModelReply.text("이어서 답합니다"));

        assertThat(orchestratorService.handle(ctx, "이어서 질문")).isEqualTo("이어서 답합니다");

        List<AgentMessage> sent = fakeModel.invocations().getFirst().history();
        assertThat(ContextFitter.total(sent)).isLessThanOrEqualTo((int) (32768 * 0.45));
        assertThat(sent.getLast().text()).isEqualTo("이어서 질문");
        assertThat(sent).filteredOn(m -> m.role() == Role.TOOL).first()
                .satisfies(m -> assertThat(m.result()).startsWith("[이전 도구 결과 생략"));
        assertThat(sent).filteredOn(m -> m.role() == Role.USER).extracting(AgentMessage::text)
                .contains("이전 질문 0", "이전 질문 11");   // 대화 흐름(질문·답)은 유지
        // DB 원본은 그대로
        assertThat(saved()).filteredOn(m -> m.getRole() == Role.TOOL).map(this::decode)
                .allSatisfy(m -> assertThat(m.result()).isEqualTo("y".repeat(8000)));
    }

    @Test
    void 이전_대화_이력을_이어서_모델에_전달() {
        fakeModel.reply(ModelReply.text("첫 답")).reply(ModelReply.text("둘째 답"));

        orchestratorService.handle(ctx, "첫 질문");
        orchestratorService.handle(ctx, "둘째 질문");

        assertThat(fakeModel.invocations().get(1).history()).extracting(AgentMessage::text)
                .containsExactly("첫 질문", "첫 답", "둘째 질문");
        assertThat(fakeModel.invocations().get(0).tools()).extracting(d -> d.name())
                .contains("file_list", "file_read", "file_write", "file_edit", "ssh_exec",
                        "worker_file", "worker_server", "fake_tool");
    }

    private List<ChatMessage> saved() {
        return chatMessageRepository.findByMpidOrderBySeqAsc(ctx.chatId());
    }

    private AgentMessage decode(ChatMessage m) {
        return codec.decode(m.getRole(), m.getJsonText());
    }

    @Test
    void S3_금지_명령_BLOCKED도_나머지_호출은_건너뛰고_도구_없이_보고() {
        fakeTool("fake_tool").behavior(args -> {
            throw new com.personalagent.tool.exception.ToolFailureException("BLOCKED", "절대 실행하지 않는 명령입니다: 테스트");
        });
        fakeModel.reply(ModelReply.toolCalls(
                        new ToolCallRequest("c1", "fake_tool", "{}"),
                        new ToolCallRequest("c2", "fake_tool", "{}")))
                .reply(ModelReply.text("실행하지 않는 명령이라 멈췄습니다"));

        String reply = orchestratorService.handle(ctx, "지워줘");

        assertThat(reply).isEqualTo("실행하지 않는 명령이라 멈췄습니다");
        assertThat(fakeModel.invocations()).hasSize(2);
        assertThat(fakeModel.invocations().get(1).tools()).isEmpty();
        assertThat(fakeTool("fake_tool").calls()).hasSize(1);
        List<AgentMessage> tools = saved().stream().filter(m -> m.getRole() == Role.TOOL).map(this::decode).toList();
        assertThat(tools.get(0).result()).contains("\"error\":\"BLOCKED\"");
        assertThat(tools.get(1).result()).contains("SKIPPED");
    }
}
