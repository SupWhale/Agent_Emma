package com.personalagent.chat.support;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import com.personalagent.model.dto.AgentMessage;
import com.personalagent.model.dto.Role;
import com.personalagent.model.dto.ToolCallRequest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * AgentMessage ↔ chat_message.json_text 변환.
 * <ul>
 *   <li>USER: {"text": "..."}</li>
 *   <li>ASSISTANT: {"text": "..." | null, "tool_calls": [{"id", "name", "arguments": "원본 문자열"}]}</li>
 *   <li>TOOL: {"tool_call_id", "name", "result"}</li>
 *   <li>NOTICE: {"text": "..."}</li>
 * </ul>
 */
@Component
public class MessageJsonCodec {

    private final ObjectMapper objectMapper;

    public MessageJsonCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** 메시지 → json_text. */
    public String encode(AgentMessage m) {
        ObjectNode node = objectMapper.createObjectNode();
        switch (m.role()) {
            case USER -> node.put("text", m.text());
            case ASSISTANT -> {
                node.put("text", m.text());
                ArrayNode calls = node.putArray("tool_calls");
                for (ToolCallRequest c : m.toolCalls()) {
                    calls.addObject()
                            .put("id", c.id())
                            .put("name", c.name())
                            .put("arguments", c.argumentsJson());
                }
            }
            case TOOL -> node.put("tool_call_id", m.toolCallId())
                    .put("name", m.toolName())
                    .put("result", m.result());
            case NOTICE -> node.put("text", m.text());
        }
        return node.toString();
    }

    /** json_text → 메시지. */
    public AgentMessage decode(Role role, String json) {
        JsonNode node = objectMapper.readTree(json);
        return switch (role) {
            case USER -> AgentMessage.user(text(node, "text"));
            case ASSISTANT -> {
                List<ToolCallRequest> calls = new ArrayList<>();
                JsonNode arr = node.get("tool_calls");
                if (arr != null && arr.isArray()) {
                    for (JsonNode c : arr) {
                        calls.add(new ToolCallRequest(text(c, "id"), text(c, "name"), text(c, "arguments")));
                    }
                }
                yield AgentMessage.assistant(text(node, "text"), calls);
            }
            case TOOL -> AgentMessage.tool(text(node, "tool_call_id"), text(node, "name"), text(node, "result"));
            case NOTICE -> AgentMessage.notice(text(node, "text"));
        };
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }
}
