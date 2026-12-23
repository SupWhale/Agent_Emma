package com.personalagent.mcp.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.personalagent.TestProps;
import com.personalagent.config.AgentProperties.Mcp.ApprovalMode;

/** MCP_ACCESS_TOKEN이 없으면 /mcp 전체 거부 (C1의 토큰 미설정). */
class McpAuthFilterTest {

    @Test
    void 토큰이_설정되지_않으면_빈_Bearer도_거부() throws Exception {
        McpAuthFilter filter = new McpAuthFilter(TestProps.mcp("", ApprovalMode.CALLER, List.of()));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("Authorization", "Bearer ");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("비활성");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void 토큰이_맞으면_통과() throws Exception {
        McpAuthFilter filter = new McpAuthFilter(TestProps.mcp("secret", ApprovalMode.CALLER, List.of()));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.addHeader("Authorization", "bearer secret");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }
}
