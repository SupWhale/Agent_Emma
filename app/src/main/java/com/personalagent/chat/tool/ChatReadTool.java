package com.personalagent.chat.tool;

import java.time.Duration;
import java.util.List;

import org.springframework.stereotype.Component;

import com.personalagent.chat.service.ChatService;
import com.personalagent.common.exception.AgentException;
import com.personalagent.config.AgentProperties;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.support.ToolArgs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** 지난 대화 읽기 (docs/design/memory-skills-design.md 6장). around(검색 결과의 seq)가 있으면 그 앞뒤, 없으면 최근. */
@Component
public class ChatReadTool implements AgentTool {

    /** 결과의 메시지 본문 합계 (도구 결과 한도 안에 들도록). */
    static final int TEXT_BUDGET = 6000;
    private static final int MESSAGE_LIMIT = 1000;

    private final ChatService chatService;
    private final ObjectMapper objectMapper;
    private final String userId;

    public ChatReadTool(ChatService chatService, ObjectMapper objectMapper, AgentProperties props) {
        this.chatService = chatService;
        this.objectMapper = objectMapper;
        this.userId = props.auth().userId();
    }

    @Override
    public String name() {
        return "chat_read";
    }

    @Override
    public String description() {
        return "지난 대화의 사용자·엠마 메시지를 읽습니다. around에 chat_search 결과의 seq를 주면 그 앞뒤를, 없으면 최근 메시지를 "
                + "시간순으로 돌려줍니다.";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "chat_id":{"type":"integer","description":"대화 번호"},
                  "around":{"type":"integer","description":"이 메시지 순번(seq) 앞뒤를 읽음 (선택)"},
                  "limit":{"type":"integer","description":"메시지 수 (1~30, 기본 10)"}
                },"required":["chat_id"]}""";
    }

    @Override
    public boolean dangerous() {
        return false;
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(10);
    }

    @Override
    public String execute(JsonNode args, ToolContext ctx) {
        Integer chatId = ToolArgs.optionalPositiveInt(args, "chat_id");
        if (chatId == null) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "chat_id(정수)가 필요합니다");
        }
        Integer limit = ToolArgs.optionalPositiveInt(args, "limit");
        List<ChatService.ReadItem> items;
        try {
            items = chatService.read(chatId.longValue(), userId, ToolArgs.optionalPositiveInt(args, "around"),
                    limit == null ? 10 : limit);
        } catch (AgentException e) {
            throw new ToolFailureException("CHAT_NOT_FOUND", "대화가 없습니다: " + chatId);
        }
        int each = items.isEmpty() ? MESSAGE_LIMIT : Math.min(MESSAGE_LIMIT, Math.max(200, TEXT_BUDGET / items.size()));
        ArrayNode messages = objectMapper.createArrayNode();
        for (ChatService.ReadItem m : items) {
            String text = m.text().length() <= each ? m.text() : m.text().substring(0, each) + "…";
            messages.addObject().put("seq", m.seq()).put("role", m.role().name().toLowerCase(java.util.Locale.ROOT))
                    .put("at", m.at() == null ? null : m.at().toString()).put("text", text);
        }
        ObjectNode out = objectMapper.createObjectNode().put("chat_id", chatId);
        out.set("messages", messages);
        return out.toString();
    }
}
