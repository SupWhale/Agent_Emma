package com.personalagent.chat.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.personalagent.IntegrationTestSupport;
import com.personalagent.chat.entity.ChatMessage;
import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.chat.support.MessageJsonCodec;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;

/** 긴 대화의 모델용 이력: 최근 범위만 읽어도 전체를 읽어 윈도우를 적용한 것과 같다. */
class MessageHistoryIntegrationTest extends IntegrationTestSupport {

    @Autowired
    ChatService chatService;
    @Autowired
    MessageService messageService;
    @Autowired
    ChatMessageRepository chatMessageRepository;
    @Autowired
    MessageJsonCodec codec;
    @Autowired
    AgentProperties props;

    Long chatId;

    void append(AgentMessage m) {
        messageService.append(chatId, m, "owner");
    }

    /** 전체를 읽어 윈도우를 적용한 이력 (중단 보정이 필요 없는 대화). */
    List<AgentMessage> fullWindow() {
        List<AgentMessage> all = new ArrayList<>();
        for (ChatMessage m : chatMessageRepository.findByMpidOrderBySeqAsc(chatId)) {
            all.add(codec.decode(m.getRole(), m.getJsonText()));
        }
        return MessageService.window(all, props.history().maxMessages());
    }

    @Test
    void 최대_개수를_넘는_대화는_최근_범위의_첫_USER부터() {
        chatId = chatService.create("owner").getPid();
        for (int i = 0; i < 40; i++) {                       // 160개 > max-messages(100)
            append(AgentMessage.user("u" + i));
            append(AgentMessage.assistant(null, List.of(new ToolCallRequest("c" + i, "fake_tool", "{}"))));
            append(AgentMessage.tool("c" + i, "fake_tool", "r" + i));
            append(AgentMessage.assistant("a" + i, List.of()));
        }

        List<AgentMessage> history = messageService.loadHistory(chatId);

        assertThat(history).isEqualTo(fullWindow());
        assertThat(history.getFirst().text()).isEqualTo("u15");   // 최근 100개는 c14의 TOOL부터 → 다음 USER
        assertThat(history.getLast().text()).isEqualTo("a39");
    }

    @Test
    void 최근_범위에_USER가_없으면_앞쪽의_마지막_USER부터() {
        chatId = chatService.create("owner").getPid();
        append(AgentMessage.user("이전 질문"));
        append(AgentMessage.assistant("이전 답", List.of()));
        append(AgentMessage.user("긴 작업"));
        for (int i = 0; i < 60; i++) {                       // USER 없이 120개
            append(AgentMessage.assistant(null, List.of(new ToolCallRequest("c" + i, "fake_tool", "{}"))));
            append(AgentMessage.tool("c" + i, "fake_tool", "r" + i));
        }
        append(AgentMessage.assistant("끝", List.of()));

        List<AgentMessage> history = messageService.loadHistory(chatId);

        assertThat(history).isEqualTo(fullWindow());
        assertThat(history.getFirst().text()).isEqualTo("긴 작업");
        assertThat(history).hasSize(122);
    }

    @Test
    void 최근_범위_밖의_중단된_도구_호출도_보정한다() {
        chatId = chatService.create("owner").getPid();
        append(AgentMessage.user("질문"));
        append(AgentMessage.assistant(null, List.of(new ToolCallRequest("c1", "fake_tool", "{}"))));
        for (int i = 0; i < 110; i++) {                      // 결과 없이 USER만 이어짐 → 최근 범위에 ASSISTANT 없음
            append(AgentMessage.user("q" + i));
        }

        List<AgentMessage> history = messageService.loadHistory(chatId);

        AgentMessage last = history.getLast();
        assertThat(last.role()).isEqualTo(Role.TOOL);
        assertThat(last.toolCallId()).isEqualTo("c1");
        assertThat(last.result()).contains("INTERRUPTED");
        // 보정 결과는 저장되어 다음 조회에서 다시 보정하지 않는다
        assertThat(messageService.loadHistory(chatId)).isEqualTo(history);
    }
}
