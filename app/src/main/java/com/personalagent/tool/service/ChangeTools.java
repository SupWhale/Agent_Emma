package com.personalagent.tool.service;

import org.springframework.stereotype.Component;

import com.personalagent.tool.AgentTool;
import com.personalagent.tool.client.dto.ClientToolSpec;
import com.personalagent.tool.client.service.ClientToolCatalog;

/**
 * 파일·시스템을 바꿀 수 있는 도구인지 판단한다. 승인이 필요한 위험 도구(서버·CLI)와,
 * 내부에서 그런 도구를 쓸 수 있는 worker가 해당한다.
 */
@Component
public class ChangeTools {

    private final ToolRegistry toolRegistry;
    private final ClientToolCatalog clientToolCatalog;

    public ChangeTools(ToolRegistry toolRegistry, ClientToolCatalog clientToolCatalog) {
        this.toolRegistry = toolRegistry;
        this.clientToolCatalog = clientToolCatalog;
    }

    /** 변경을 일으킬 수 있는 도구 여부. */
    public boolean isChanging(String name) {
        if (name == null) {
            return false;
        }
        if (name.startsWith("worker_")) {
            return true;
        }
        return toolRegistry.find(name).map(AgentTool::dangerous).orElse(false)
                || clientToolCatalog.find(name).map(ClientToolSpec::dangerous).orElse(false);
    }
}
