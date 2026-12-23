package com.personalagent.chat.tool;

import java.time.Duration;

import org.springframework.stereotype.Component;

import com.personalagent.chat.service.ChatService;
import com.personalagent.config.AgentProperties;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.support.ToolArgs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** 지난 대화 검색 (docs/design/memory-skills-design.md 6장). 사용자·엠마 메시지 본문에 낱말이 모두 든 것을 최신순으로. */
@Component
public class ChatSearchTool implements AgentTool {

    private final ChatService chatService;
    private final ObjectMapper objectMapper;
    private final String userId;

    public ChatSearchTool(ChatService chatService, ObjectMapper objectMapper, AgentProperties props) {
        this.chatService = chatService;
        this.objectMapper = objectMapper;
        this.userId = props.auth().userId();
    }

    @Override
    public String name() {
        return "chat_search";
    }

    @Override
    public String description() {
        return "지난 대화에서 사용자·엠마 메시지를 검색합니다. 띄어쓰기로 나눈 낱말이 모두 든 메시지를 최신순으로 돌려줍니다. "
                + "더 읽으려면 결과의 chat_id와 seq로 chat_read를 부릅니다.";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "query":{"type":"string","description":"찾을 낱말 (2~100자, 띄어쓰기로 여러 낱말)"},
                  "limit":{"type":"integer","description":"결과 수 (1~20, 기본 10)"}
                },"required":["query"]}""";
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
        String query = ToolArgs.requiredString(args, "query").strip();
        if (query.length() < 2 || query.length() > 100) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "query는 2~100자여야 합니다");
        }
        Integer limit = ToolArgs.optionalPositiveInt(args, "limit");
        ArrayNode results = objectMapper.createArrayNode();
        for (ChatService.SearchHit h : chatService.search(userId, query, limit == null ? 10 : limit)) {
            ObjectNode r = results.addObject().put("chat_id", h.chatId()).put("title", h.title()).put("seq", h.seq())
                    .put("role", h.role().name().toLowerCase(java.util.Locale.ROOT))
                    .put("at", h.at() == null ? null : h.at().toString()).put("snippet", h.snippet());
            if (h.chatId().equals(ctx.chatId())) {
                r.put("current", true);
            }
        }
        ObjectNode out = objectMapper.createObjectNode();
        out.set("results", results);
        return out.toString();
    }
}
