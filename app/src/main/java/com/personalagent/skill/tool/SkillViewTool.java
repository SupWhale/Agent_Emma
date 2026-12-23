package com.personalagent.skill.tool;

import java.time.Duration;

import org.springframework.stereotype.Component;

import com.personalagent.orchestrator.service.PromptSnapshots;
import com.personalagent.skill.dto.Skill;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.support.ToolArgs;

import tools.jackson.databind.JsonNode;

/** 스킬 본문 읽기 (docs/design/memory-skills-design.md 5.3). 이 세션의 스냅샷에 있는 스킬만. 세션에 스킬이 없으면 모델에 주지 않는다. */
@Component
public class SkillViewTool implements AgentTool {

    public static final String NAME = "skill_view";

    private final PromptSnapshots snapshots;

    public SkillViewTool(PromptSnapshots snapshots) {
        this.snapshots = snapshots;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "스킬(작업 절차)의 본문을 읽습니다. 시스템 프롬프트의 스킬 목록에 있는 이름을 줍니다.";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "name":{"type":"string","description":"스킬 이름 (스킬 목록의 이름)"}
                },"required":["name"]}""";
    }

    @Override
    public boolean dangerous() {
        return false;
    }

    @Override
    public Duration timeout() {
        return Duration.ofSeconds(5);
    }

    @Override
    public String execute(JsonNode args, ToolContext ctx) {
        String name = ToolArgs.requiredString(args, "name").strip();
        PromptSnapshots.Snapshot snapshot = snapshots.find(ctx.sessionId()).orElse(null);
        Skill skill = snapshot == null ? null : snapshot.skill(name).orElse(null);
        if (skill == null) {
            String names = snapshot == null ? "" : String.join(", ", snapshot.skills().stream().map(Skill::name).toList());
            throw new ToolFailureException("UNKNOWN_SKILL", "스킬이 없습니다: " + name
                    + (names.isEmpty() ? "" : ". 쓸 수 있는 스킬: " + names));
        }
        return "[스킬 " + skill.name() + " (" + skill.origin() + " " + skill.location() + ")]\n" + skill.body();
    }
}
