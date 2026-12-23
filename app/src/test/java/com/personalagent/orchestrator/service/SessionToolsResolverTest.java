package com.personalagent.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.personalagent.TestProps;
import com.personalagent.config.AgentProperties;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.SessionContext;
import com.personalagent.orchestrator.dto.SessionTools;
import com.personalagent.tool.FakeTool;
import com.personalagent.tool.client.service.ClientToolCatalog;
import com.personalagent.tool.service.ToolRegistry;

/** 세션 유형별 도구 구성 (설계서 mcp-host-design.md 4.5). */
class SessionToolsResolverTest {

    final AgentProperties props = TestProps.create(Path.of("."));
    final SessionToolsResolver resolver = new SessionToolsResolver(
            new ToolRegistry(List.of(new FakeTool("file_read", false), new FakeTool("file_write", true),
                    new FakeTool("ssh_exec", true))),
            new ClientToolCatalog(props), null);

    static SessionContext ctx(ClientInfo client) {
        return new SessionContext("s", 1L, "owner", "main", "local", client);
    }

    @Test
    void 웹과_호스트_없는_MCP는_모두_서버() {
        SessionTools tools = resolver.resolve(ctx(ClientInfo.mcp()));
        assertThat(tools.routes()).containsEntry("file_read", SessionTools.ToolRoute.SERVER)
                .containsEntry("file_write", SessionTools.ToolRoute.SERVER)
                .containsEntry("ssh_exec", SessionTools.ToolRoute.SERVER);
    }

    @Test
    void 대화형_CLI는_선언하지_않은_파일_도구를_서버에서_그대로_씀() {
        ClientInfo cli = new ClientInfo(ClientInfo.CLI, "0.4.0", List.of("file_read"), "proj", "darwin", "zsh", null);
        SessionTools tools = resolver.resolve(ctx(cli));
        assertThat(tools.routes()).containsEntry("file_read", SessionTools.ToolRoute.CLIENT)
                .containsEntry("file_write", SessionTools.ToolRoute.SERVER);
    }

    @Test
    void 호스트_작업은_선언한_로컬_도구와_서버의_ssh_exec만() {
        ClientInfo host = ClientInfo.mcpOnHost("mac", List.of("file_read", "shell_exec"), "proj", "darwin", "zsh",
                "aaaa");
        SessionTools tools = resolver.resolve(ctx(host));
        assertThat(tools.routes()).containsOnlyKeys("file_read", "shell_exec", "ssh_exec")
                .containsEntry("file_read", SessionTools.ToolRoute.CLIENT)
                .containsEntry("shell_exec", SessionTools.ToolRoute.CLIENT)
                .containsEntry("ssh_exec", SessionTools.ToolRoute.SERVER);
    }
}
