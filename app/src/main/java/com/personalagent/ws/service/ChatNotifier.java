package com.personalagent.ws.service;

import org.springframework.stereotype.Component;

import com.personalagent.chat.service.MessageService;
import com.personalagent.config.AgentProperties;
import com.personalagent.model.dto.AgentMessage;
import com.personalagent.ws.protocol.ChatNoticeMessage;

import tools.jackson.databind.JsonNode;

/**
 * 요청 없이 생긴 알림(NOTICE)을 대화에 저장하고 그 대화를 연 연결에 {@code chat.notice}로 보낸다.
 * 백그라운드 명령의 끝과 예약 작업 결과에 쓴다 (docs/design/background-schedule-design.md 2.3·3.5). 알림은 모델에 보내지 않는다.
 */
@Component
public class ChatNotifier {

    static final int MAX_COMMAND_CHARS = 200;
    static final int MAX_TAIL_CHARS = 1000;

    private final MessageService messageService;
    private final WsSessionRegistry registry;
    private final WsSender sender;
    private final String agentId;

    public ChatNotifier(MessageService messageService, WsSessionRegistry registry, WsSender sender,
                        AgentProperties props) {
        this.messageService = messageService;
        this.registry = registry;
        this.sender = sender;
        this.agentId = props.agentId();
    }

    /**
     * 알림 저장 후 전송.
     *
     * @param exceptSessionId 보내지 않을 연결 (알림을 보낸 쪽이 이미 표시함). 없으면 null
     */
    public void notify(Long chatId, String text, String exceptSessionId) {
        messageService.append(chatId, AgentMessage.notice(text), agentId);
        ChatNoticeMessage message = new ChatNoticeMessage(chatId, text);
        registry.sessionsOf(chatId).stream().filter(s -> !s.equals(exceptSessionId))
                .forEach(s -> sender.notice(s, message));
    }

    /** pa의 process.exited → 알림 글. 예: "⏹ 백그라운드 명령 p1 끝남 (exit 0, 3분 12초): npm run build" + 끝 줄 */
    public static String processExitedText(JsonNode m) {
        String how = m.hasNonNull("error") ? m.get("error").asString()
                : "exit " + (m.hasNonNull("exit_code") ? m.get("exit_code").asString() : "?");
        StringBuilder b = new StringBuilder("⏹ 백그라운드 명령 ")
                .append(cut(m.path("process_id").asString(""), 20)).append(" 끝남 (").append(how).append(", ")
                .append(duration(m.path("elapsed_sec").asLong(0))).append("): ")
                .append(cut(m.path("command").asString("").replaceAll("\\s+", " ").strip(), MAX_COMMAND_CHARS));
        String tail = m.path("output_tail").asString("").strip();
        if (!tail.isEmpty()) {
            b.append('\n').append(tail.length() <= MAX_TAIL_CHARS ? tail : tail.substring(tail.length() - MAX_TAIL_CHARS));
        }
        if (m.hasNonNull("output_file")) {
            b.append("\n전체 출력: ").append(cut(m.get("output_file").asString(), MAX_COMMAND_CHARS));
        }
        return b.toString();
    }

    /** 걸린 시간. 예: 45초, 3분 12초 */
    static String duration(long sec) {
        long s = Math.max(0, sec);
        return s < 60 ? s + "초" : s / 60 + "분" + (s % 60 == 0 ? "" : " " + s % 60 + "초");
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
