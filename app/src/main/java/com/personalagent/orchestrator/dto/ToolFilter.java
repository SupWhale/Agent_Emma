package com.personalagent.orchestrator.dto;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 세션에서 쓸 도구·worker를 고르는 패턴 (docs/design/loop-control-design.md 5장). 이름 그대로이거나 '*'가 든 패턴(예: file_*).
 * 묶음 이름(agent.mcp.toolsets)은 만들 때 그 패턴들로 펼친다. 세션 정보에 없으면(null) 모두 쓴다.
 */
public record ToolFilter(List<String> patterns) {

    public ToolFilter {
        patterns = List.copyOf(patterns);
    }

    public boolean allows(String name) {
        return patterns.stream().anyMatch(p -> matches(p, name));
    }

    public static boolean matches(String pattern, String name) {
        if (!pattern.contains("*")) {
            return pattern.equals(name);
        }
        String regex = Arrays.stream(pattern.split("\\*", -1)).map(Pattern::quote).collect(Collectors.joining(".*"));
        return name.matches(regex);
    }
}
