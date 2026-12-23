package com.personalagent.orchestrator.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.model.dto.ToolDefinition;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.orchestrator.dto.SessionTools;
import com.personalagent.orchestrator.dto.ToolFilter;
import com.personalagent.tool.client.service.ClientToolCatalog;
import com.personalagent.tool.service.ToolRegistry;
import com.personalagent.worker.service.WorkerRegistry;

/** 세션의 클라이언트 유형에 따라 도구 목록과 실행 위치를 계산한다. */
@Component
public class SessionToolsResolver {

    private final ToolRegistry toolRegistry;
    private final ClientToolCatalog clientToolCatalog;
    private final WorkerRegistry workerRegistry;

    public SessionToolsResolver(ToolRegistry toolRegistry, ClientToolCatalog clientToolCatalog,
                                WorkerRegistry workerRegistry) {
        this.toolRegistry = toolRegistry;
        this.clientToolCatalog = clientToolCatalog;
        this.workerRegistry = workerRegistry;
    }

    /**
     * 세션 도구 구성. cli 세션에서 채택된 로컬 도구는 같은 이름의 서버 도구를 대체한다.
     * 작업 호스트에서 실행하는 MCP 작업은 호스트가 선언한 로컬 도구를 쓰고, 로컬 도구와 이름이 같은 서버 도구(파일 도구)는
     * 호스트가 선언하지 않았어도 넣지 않는다 (읽기 전용 호스트에서 쓰기만 서버 작업 공간으로 가지 않게).
     */
    public SessionTools resolve(SessionContext ctx) {
        ClientInfo client = ctx.client();
        boolean local = client.isCli() || client.targetsHost();
        List<String> clientTools = local ? acceptedClientTools(client) : List.of();
        Map<String, SessionTools.ToolRoute> routes = new LinkedHashMap<>();
        Map<String, ToolDefinition> definitions = new LinkedHashMap<>();
        for (ToolDefinition d : toolRegistry.allDefinitions()) {
            if (!ctx.allows(d.name())) {
                continue;   // run_task의 tools로 고르지 않은 도구
            }
            if (client.targetsHost() && clientToolCatalog.find(d.name()).isPresent()) {
                continue;
            }
            if (!clientTools.contains(d.name())) {
                routes.put(d.name(), SessionTools.ToolRoute.SERVER);
                definitions.put(d.name(), d);
            }
        }
        for (String name : clientTools) {
            if (!ctx.allows(name)) {
                continue;
            }
            routes.put(name, SessionTools.ToolRoute.CLIENT);
            definitions.put(name, clientToolCatalog.find(name).orElseThrow().definition());
        }
        return new SessionTools(routes, definitions);
    }

    /** 클라이언트가 선언한 도구 중 서버 카탈로그에 있는 것. */
    public List<String> acceptedClientTools(ClientInfo client) {
        return clientToolCatalog.accept(client.tools());
    }

    /** 선언한 이름 중 서버 카탈로그에 있는 것 (작업 호스트 등록). */
    public List<String> acceptedClientTools(java.util.Collection<String> declared) {
        return clientToolCatalog.accept(declared);
    }

    /**
     * run_task의 tools 항목(도구·worker 이름, '*' 패턴, 묶음 이름)을 필터로 만든다 (docs/design/loop-control-design.md 5장).
     * 아무 도구·worker와도 맞지 않는 항목이 있으면 INVALID_ARGUMENT와 쓸 수 있는 묶음·이름.
     */
    public ToolFilter toolFilter(List<String> entries, Map<String, List<String>> toolsets) {
        Set<String> known = new TreeSet<>(toolRegistry.names());
        known.addAll(clientToolCatalog.names());
        workerRegistry.definitions().forEach(d -> known.add(d.name()));
        List<String> patterns = new ArrayList<>();
        for (String raw : entries) {
            String entry = raw == null ? "" : raw.strip();
            List<String> expanded = toolsets.getOrDefault(entry, List.of(entry));
            boolean matched = expanded.stream().anyMatch(p -> known.stream().anyMatch(n -> ToolFilter.matches(p, n)));
            if (entry.isEmpty() || !matched) {
                throw new AgentException(ErrorCode.INVALID_ARGUMENT,
                        "tools의 항목이 어떤 도구와도 맞지 않습니다: '" + entry + "'. 묶음: " + String.join(", ", toolsets.keySet())
                                + " / 도구: " + String.join(", ", known));
            }
            patterns.addAll(expanded);
        }
        return new ToolFilter(patterns);
    }

    /** 메인 도구 목록 = 세션 도구 정의 + 모든 worker 정의. */
    public List<ToolDefinition> mainDefinitions(SessionTools tools) {
        return Stream.concat(tools.definitions().values().stream(), workerRegistry.definitions().stream())
                .toList();
    }
}
