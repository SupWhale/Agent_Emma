package com.personalagent.tool.service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.tool.AgentTool;

/** 등록된 도구를 이름으로 관리한다. */
@Component
public class ToolRegistry {

    private final Map<String, AgentTool> tools;

    public ToolRegistry(List<AgentTool> tools) {
        Map<String, AgentTool> map = new LinkedHashMap<>();
        for (AgentTool t : tools) {
            if (map.put(t.name(), t) != null) {
                throw new IllegalStateException("도구 이름이 중복됩니다: " + t.name());
            }
        }
        this.tools = Map.copyOf(map);
    }

    /** 이름으로 도구 조회. */
    public Optional<AgentTool> find(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    /** 등록된 도구 이름 전체. */
    public Set<String> names() {
        return tools.keySet();
    }

    /** 등록된 전체 도구의 정의. */
    public List<ToolDefinition> allDefinitions() {
        return definitions(tools.values());
    }

    /** 지정한 이름들의 도구 정의 (등록되지 않은 이름은 제외). */
    public List<ToolDefinition> definitionsOf(Collection<String> names) {
        return definitions(names.stream().map(tools::get).filter(t -> t != null).toList());
    }

    private static List<ToolDefinition> definitions(Collection<AgentTool> list) {
        return list.stream()
                .map(t -> new ToolDefinition(t.name(), t.description(), t.inputSchema()))
                .toList();
    }
}
