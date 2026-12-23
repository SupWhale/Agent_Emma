package com.personalagent.memory.tool;

import java.time.Duration;

import org.springframework.stereotype.Component;

import com.personalagent.config.AgentProperties;
import com.personalagent.memory.service.MemoryService;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.support.ToolArgs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 장기 기억 고치기 (docs/design/memory-skills-design.md 4.2). 위험 도구: 기억은 다음 모든 세션의 프롬프트에 들어가므로 승인을 거친다.
 * 결과에는 두 대상의 지금 목록을 돌려준다(프롬프트의 기억은 세션을 시작할 때의 내용이라).
 */
@Component
public class MemoryTool implements AgentTool {

    private final MemoryService memory;
    private final ObjectMapper objectMapper;
    private final String userId;

    public MemoryTool(MemoryService memory, ObjectMapper objectMapper, AgentProperties props) {
        this.memory = memory;
        this.objectMapper = objectMapper;
        this.userId = props.auth().userId();
    }

    @Override
    public String name() {
        return "memory";
    }

    @Override
    public String description() {
        return "다음 대화에도 기억할 내용을 저장합니다. target: user(사용자에 대한 사실·선호, 1000자), memory(작업 환경·규칙 메모, "
                + "2000자). action: add(더하기), replace(old_text가 든 항목을 content로 바꾸기), remove(old_text가 든 항목 빼기). "
                + "항목은 한 줄로 짧게. 결과로 지금 목록을 돌려줍니다.";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "action":{"type":"string","enum":["add","replace","remove"]},
                  "target":{"type":"string","enum":["user","memory"]},
                  "content":{"type":"string","description":"저장할 내용 (add·replace, 300자까지)"},
                  "old_text":{"type":"string","description":"바꾸거나 뺄 항목의 일부 (replace·remove)"}
                },"required":["action","target"]}""";
    }

    @Override
    public boolean dangerous() {
        return true;
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(10);
    }

    @Override
    public String execute(JsonNode args, ToolContext ctx) {
        String action = ToolArgs.requiredString(args, "action");
        MemoryService.Target target = MemoryService.Target.parse(ToolArgs.requiredString(args, "target"))
                .orElseThrow(() -> new ToolFailureException("INVALID_ARGUMENTS", "target은 user 또는 memory여야 합니다"));
        MemoryService.Result r = memory.apply(userId, action, target, text(args, "content"), text(args, "old_text"));
        ObjectNode out = objectMapper.createObjectNode().put("ok", true);
        out.set("entries", objectMapper.valueToTree(r.entries()));
        out.set("usage", objectMapper.valueToTree(r.usage()));
        return out.toString();
    }

    private static String text(JsonNode args, String field) {
        JsonNode v = args.get(field);
        return v != null && v.isString() ? v.asString() : null;
    }
}
