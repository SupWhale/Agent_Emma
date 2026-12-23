package com.personalagent.worker.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.personalagent.config.AgentProperties;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.tool.service.ToolRegistry;
import com.personalagent.worker.dto.WorkerDefinition;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code agent.workers} 설정으로 Worker 정의를 만든다.
 * 시작 시 worker tools가 모두 등록된 tool인지, worker 이름이 tool 이름과 겹치지 않는지 검증한다.
 */
@Component
public class WorkerRegistry {

    private final Map<String, WorkerDefinition> workers;
    private final List<ToolDefinition> definitions;

    public WorkerRegistry(AgentProperties props, ToolRegistry toolRegistry, ObjectMapper objectMapper) {
        Map<String, WorkerDefinition> map = new LinkedHashMap<>();
        props.workers().forEach((name, w) -> {
            if (toolRegistry.find(name).isPresent()) {
                throw new IllegalStateException("worker 이름이 tool 이름과 겹칩니다: " + name);
            }
            for (String tool : w.tools()) {
                if (toolRegistry.find(tool).isEmpty()) {
                    throw new IllegalStateException("worker " + name + "의 tool이 등록되어 있지 않습니다: " + tool);
                }
            }
            map.put(name, new WorkerDefinition(name, w.description(), read(w.systemPrompt(), name),
                    List.copyOf(w.tools()), w.maxSteps(), w.timeout()));
        });
        this.workers = Map.copyOf(map);
        this.definitions = map.values().stream()
                .map(w -> new ToolDefinition(w.name(), w.description(), inputSchema(objectMapper)))
                .toList();
    }

    /** 이름으로 worker 조회. */
    public Optional<WorkerDefinition> find(String name) {
        return Optional.ofNullable(workers.get(name));
    }

    /** 모델에 노출하는 worker 도구 정의 목록. */
    public List<ToolDefinition> definitions() {
        return definitions;
    }

    /** tasks로 한 번에 맡길 수 있는 작업 수. */
    public static final int MAX_TASKS = 5;

    /** worker 도구 입력: task 또는 tasks(차례로 실행), context(부모가 이미 아는 내용, docs/design/loop-control-design.md 4장). */
    private static String inputSchema(ObjectMapper objectMapper) {
        ObjectNode schema = objectMapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("task").put("type", "string")
                .put("description", "위임할 작업의 목표와 끝나는 조건 (tasks가 없을 때 필수)");
        props.putObject("context").put("type", "string")
                .put("description", "이미 읽은 내용·지켜야 할 제약 등 작업에 필요한 정보 (선택). 각 작업 지시 뒤에 붙는다");
        ObjectNode tasks = props.putObject("tasks").put("type", "array")
                .put("description", "서로 관계없는 작업 여러 개 (최대 " + MAX_TASKS + "개). 차례로 실행하고 결과를 번호를 붙여 돌려준다");
        tasks.put("maxItems", MAX_TASKS).putObject("items").put("type", "string");
        return schema.toString();
    }

    private static String read(org.springframework.core.io.Resource resource, String name) {
        try {
            return resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("worker 시스템 프롬프트를 읽을 수 없습니다: " + name, e);
        }
    }
}
