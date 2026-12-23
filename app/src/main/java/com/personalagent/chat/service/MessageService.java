package com.personalagent.chat.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.personalagent.chat.entity.ChatMessage;
import com.personalagent.chat.repository.ChatMessageRepository;
import com.personalagent.chat.repository.ChatRepository;
import com.personalagent.chat.support.MessageJsonCodec;
import com.personalagent.common.support.TimeProvider;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;
import com.personalagent.redis.repository.SeqGenerator;
import com.personalagent.tool.support.ToolErrors;

/** 대화 메시지 저장과 모델용 이력 조회(중단 보정, 윈도우). */
@Service
public class MessageService {

    static final String INTERRUPTED_MESSAGE = "서버 재시작 또는 요청 중단으로 실행이 완료되지 않았습니다";

    private final ChatRepository chatRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final SeqGenerator seqGenerator;
    private final MessageJsonCodec codec;
    private final TimeProvider time;
    private final int maxMessages;

    public MessageService(ChatRepository chatRepository, ChatMessageRepository chatMessageRepository,
                          SeqGenerator seqGenerator, MessageJsonCodec codec, TimeProvider time,
                          AgentProperties props) {
        this.chatRepository = chatRepository;
        this.chatMessageRepository = chatMessageRepository;
        this.seqGenerator = seqGenerator;
        this.codec = codec;
        this.time = time;
        this.maxMessages = props.history().maxMessages();
    }

    /** 메시지 1건 저장: seq 발급 → insert → chat.dt_up 갱신. */
    @Transactional
    public AgentMessage append(Long chatId, AgentMessage message, String senderId) {
        int seq = seqGenerator.nextSeq(chatId);
        chatMessageRepository.save(new ChatMessage(chatId, seq, message.role(), limitSenderId(senderId),
                codec.encode(message)));
        chatRepository.findById(chatId).ifPresent(chat -> {
            chat.touch(time.nowLocal());
            if (message.role() == Role.USER) {
                chat.setTitleIfAbsent(message.text());   // 첫 사용자 메시지가 대화 제목
            }
            chatRepository.save(chat);
        });
        return message;
    }

    /** sender_id 컬럼(VARCHAR(50)) 길이에 맞춘다. 모델이 만든 도구 이름이 길 수 있다. */
    private static String limitSenderId(String senderId) {
        return senderId == null || senderId.length() <= 50 ? senderId : senderId.substring(0, 50);
    }

    /**
     * 모델에 전달할 이력. 중단된 도구 호출을 보정하고 최근 메시지 윈도우를 적용한 가변 목록을 반환한다.
     * 최근 maxMessages+1개만 읽고, 그 안에 USER나 ASSISTANT가 없을 때만(윈도우 시작이나 중단 보정에 더 앞의 메시지가 필요) 전체를 읽는다.
     * 둘 다 있으면 마지막 ASSISTANT와 그 뒤, 윈도우와 그 앞의 마지막 USER가 모두 이 범위 안이므로 결과는 전체를 읽은 것과 같다.
     */
    public List<AgentMessage> loadHistory(Long chatId) {
        List<AgentMessage> all = decode(
                chatMessageRepository.findByMpidOrderBySeqDesc(chatId, Limit.of(maxMessages + 1)).reversed());
        if (all.size() > maxMessages && !(contains(all, Role.USER) && contains(all, Role.ASSISTANT))) {
            all = decode(chatMessageRepository.findByMpidOrderBySeqAsc(chatId));
        }
        repairInterruptedToolCalls(chatId, all);
        return new ArrayList<>(window(all, maxMessages));
    }

    /** 모델용으로 풀어 낸다. 알림(NOTICE)은 모델에 보내지 않는다. */
    private List<AgentMessage> decode(List<ChatMessage> rows) {
        List<AgentMessage> messages = new ArrayList<>(rows.size());
        for (ChatMessage m : rows) {
            if (m.getRole() != Role.NOTICE) {
                messages.add(codec.decode(m.getRole(), m.getJsonText()));
            }
        }
        return messages;
    }

    private static boolean contains(List<AgentMessage> messages, Role role) {
        return messages.stream().anyMatch(m -> m.role() == role);
    }

    /** 마지막 ASSISTANT의 tool_call 중 TOOL 응답이 없는 것에 INTERRUPTED 결과를 저장·추가한다. */
    private void repairInterruptedToolCalls(Long chatId, List<AgentMessage> all) {
        int lastAssistant = -1;
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).role() == Role.ASSISTANT) {
                lastAssistant = i;
                break;
            }
        }
        if (lastAssistant < 0 || all.get(lastAssistant).toolCalls().isEmpty()) {
            return;
        }
        Set<String> answered = new HashSet<>();
        for (int i = lastAssistant + 1; i < all.size(); i++) {
            if (all.get(i).role() == Role.TOOL) {
                answered.add(all.get(i).toolCallId());
            }
        }
        for (ToolCallRequest call : all.get(lastAssistant).toolCalls()) {
            if (!answered.contains(call.id())) {
                AgentMessage tool = AgentMessage.tool(call.id(), call.name(),
                        ToolErrors.of("INTERRUPTED", INTERRUPTED_MESSAGE));
                append(chatId, tool, call.name());
                all.add(tool);
            }
        }
    }

    /**
     * 최근 max개만 남기되 시작 위치를 그 뒤 첫 USER 메시지로 옮긴다 (tool_calls와 TOOL 결과 분리 방지).
     * 윈도우 안에 USER 메시지가 없으면 윈도우 앞쪽의 마지막 USER 메시지부터 포함한다.
     */
    static List<AgentMessage> window(List<AgentMessage> all, int max) {
        if (all.size() <= max) {
            return all;
        }
        int start = all.size() - max;
        for (int i = start; i < all.size(); i++) {
            if (all.get(i).role() == Role.USER) {
                return all.subList(i, all.size());
            }
        }
        for (int i = start - 1; i >= 0; i--) {
            if (all.get(i).role() == Role.USER) {
                return all.subList(i, all.size());
            }
        }
        return all;
    }
}
