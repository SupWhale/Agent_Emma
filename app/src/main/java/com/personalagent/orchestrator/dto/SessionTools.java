package com.personalagent.orchestrator.dto;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.personalagent.model.dto.ToolDefinition;

/**
 * 세션에서 사용할 수 있는 도구(worker 제외)와 실행 위치.
 * web 세션은 모두 SERVER, cli 세션은 채택된 로컬 도구가 CLIENT이고 나머지 서버 도구가 SERVER다.
 */
public record SessionTools(Map<String, ToolRoute> routes, Map<String, ToolDefinition> definitions) {

    /** 도구 실행 위치. */
    public enum ToolRoute { SERVER, CLIENT }

    public SessionTools {
        // 모델에 전달하는 도구 순서를 고정하기 위해 입력 순서를 유지한다
        routes = Collections.unmodifiableMap(new LinkedHashMap<>(routes));
        definitions = Collections.unmodifiableMap(new LinkedHashMap<>(definitions));
    }

    /** 도구 실행 위치. 사용할 수 없는 도구면 empty. */
    public Optional<ToolRoute> route(String name) {
        return Optional.ofNullable(routes.get(name));
    }

    /** 지정한 이름들의 정의 (사용할 수 없는 이름 제외, 순서 유지). */
    public List<ToolDefinition> definitionsOf(Collection<String> names) {
        return names.stream().map(definitions::get).filter(d -> d != null).toList();
    }
}
