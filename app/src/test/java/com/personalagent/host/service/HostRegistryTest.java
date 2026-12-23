package com.personalagent.host.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.host.dto.HostInfo;
import com.personalagent.orchestrator.dto.ClientInfo;
import com.personalagent.orchestrator.dto.SessionContext;

class HostRegistryTest {

    final HostRegistry registry = new HostRegistry();

    static HostInfo host(String name, String sessionId, String key) {
        return new HostInfo(name, sessionId, "0.4.0", List.of("file_read"), "proj", "darwin", "zsh", key,
                HostInfo.Approval.CALLER, OffsetDateTime.now());
    }

    @Test
    void 같은_이름_같은_폴더는_교체_다른_폴더는_거절() {
        assertThat(registry.register(host("mac", "s1", "aaaa"))).isEmpty();
        assertThat(registry.register(host("mac", "s2", "aaaa"))).hasValueSatisfying(
                old -> assertThat(old.sessionId()).isEqualTo("s1"));
        assertThatThrownBy(() -> registry.register(host("mac", "s3", "bbbb")))
                .isInstanceOf(AgentException.class)
                .extracting(e -> ((AgentException) e).code()).isEqualTo(ErrorCode.CLIENT_NAME_TAKEN);
        assertThat(registry.find("mac").orElseThrow().sessionId()).isEqualTo("s2");
    }

    @Test
    void 교체된_이전_연결이_끊겨도_새_등록은_남음() {
        registry.register(host("mac", "s1", "aaaa"));
        registry.register(host("mac", "s2", "aaaa"));

        registry.unregister("s1");
        assertThat(registry.find("mac")).isPresent();
        registry.unregister("s2");
        assertThat(registry.find("mac")).isEmpty();
    }

    @Test
    void 호스트당_작업_하나만_예약하고_예약한_작업만_해제() {
        assertThat(registry.tryReserve("mac", "t1")).isTrue();
        assertThat(registry.tryReserve("mac", "t1")).isTrue();
        assertThat(registry.tryReserve("mac", "t2")).isFalse();
        registry.release("mac", "t2");
        assertThat(registry.reservedTask("mac")).contains("t1");
        registry.release("mac", "t1");
        assertThat(registry.tryReserve("mac", "t2")).isTrue();
    }

    @Test
    void 이름_규칙() {
        assertThat(HostRegistry.NAME.matcher("macbook-pro_1.local").matches()).isTrue();
        assertThat(HostRegistry.NAME.matcher("맥북-프로젝트").matches()).isTrue();
        assertThat(HostRegistry.NAME.matcher("bad name").matches()).isFalse();
        assertThat(HostRegistry.NAME.matcher("a".repeat(41)).matches()).isFalse();
    }

    @Test
    void 호스트_작업의_상태는_그때_연결된_호스트로() {
        SessionContext ctx = new SessionContext("mcp-t1", 1L, "owner", "main", "local",
                ClientInfo.mcpOnHost("mac", List.of("file_read"), "proj", "darwin", "zsh", "aaaa"));
        Supplier<String> screen = registry.screenOf(ctx);

        assertThat(screen.get()).isEqualTo("mcp-t1");   // 연결 없음: 보내도 받을 곳이 없다
        registry.register(host("mac", "s1", "aaaa"));
        assertThat(screen.get()).isEqualTo("s1");
        registry.register(host("mac", "s2", "aaaa"));
        assertThat(screen.get()).isEqualTo("s2");
        assertThat(HostRegistry.hasScreen(ctx)).isTrue();
        assertThat(HostRegistry.hasScreen(new SessionContext("mcp-t2", 1L, "owner", "main", "local",
                ClientInfo.mcp()))).isFalse();
    }
}
