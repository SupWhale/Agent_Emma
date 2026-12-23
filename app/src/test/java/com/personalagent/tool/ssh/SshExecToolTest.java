package com.personalagent.tool.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.personalagent.TestProps;
import com.personalagent.config.AgentProperties.SshHost;
import com.personalagent.config.AgentProperties;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.service.ToolExecutor;
import com.personalagent.tool.support.ToolErrors;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 21.1 S1, S2. */
class SshExecToolTest {

    final JsonMapper json = JsonMapper.builder().build();
    final ToolContext ctx = new ToolContext("s1", Path.of("."));
    final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    JSch jsch;
    Session session;
    ChannelExec channel;
    SshExecTool tool;

    @BeforeEach
    void setUp() throws Exception {
        jsch = mock(JSch.class);
        session = mock(Session.class);
        channel = mock(ChannelExec.class);
        when(jsch.getSession("tester", "10.0.0.1", 2222)).thenReturn(session);
        when(session.openChannel("exec")).thenReturn(channel);

        AgentProperties props = TestProps.create(Path.of("."), 1024, Duration.ofMillis(200),
                Map.of("home-server", new SshHost("10.0.0.1", 2222, "tester", "/keys/id_ed25519")));
        tool = new SshExecTool(props, json, () -> jsch);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void S1_설정에_없는_host는_HOST_NOT_ALLOWED() {
        assertThatThrownBy(() -> tool.execute(args("{\"host\":\"evil\",\"command\":\"ls\"}"), ctx))
                .isInstanceOf(ToolFailureException.class)
                .extracting(e -> ((ToolFailureException) e).code())
                .isEqualTo("HOST_NOT_ALLOWED");
    }

    @Test
    void S2_타임아웃이면_채널과_세션을_disconnect() throws Exception {
        when(channel.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(channel.getErrStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(channel.isClosed()).thenReturn(false);   // 명령이 끝나지 않음

        String result = new ToolExecutor(pool).executeSafely(tool, args("{\"host\":\"home-server\",\"command\":\"sleep 100\"}"), ctx);

        assertThat(result).isEqualTo(ToolErrors.of("TIMEOUT", "ssh_exec 실행 시간이 초과되었습니다"));
        verify(channel, timeout(2000)).disconnect();
        verify(session, timeout(2000)).disconnect();
    }

    @Test
    void 정상_실행이면_exit_code와_출력을_반환하고_정리() throws Exception {
        when(channel.getInputStream()).thenReturn(new ByteArrayInputStream("hello\n".getBytes(StandardCharsets.UTF_8)));
        when(channel.getErrStream()).thenReturn(new ByteArrayInputStream("warn".getBytes(StandardCharsets.UTF_8)));
        when(channel.isClosed()).thenReturn(true);
        when(channel.getExitStatus()).thenReturn(0);

        JsonNode result = json.readTree(tool.execute(args("{\"host\":\"home-server\",\"command\":\"echo hello\"}"), ctx));

        assertThat(result.get("exit_code").asInt()).isZero();
        assertThat(result.get("stdout").asString()).isEqualTo("hello\n");
        assertThat(result.get("stderr").asString()).isEqualTo("warn");
        verify(jsch).setKnownHosts("/nonexistent/known_hosts");
        verify(jsch).addIdentity("/keys/id_ed25519");
        verify(session).setConfig("StrictHostKeyChecking", "yes");
        verify(session).connect(anyInt());
        verify(channel).setCommand("echo hello");
        verify(channel).disconnect();
        verify(session).disconnect();
    }

    @Test
    void 출력이_길면_앞뒤를_남기고_결과_JSON이_한도_안에_듦() throws Exception {
        String output = "x".repeat(5000) + "\\path\n".repeat(200) + "DEPLOY_DONE ok\n";
        when(channel.getInputStream()).thenReturn(new ByteArrayInputStream(output.getBytes()));
        when(channel.getErrStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(channel.isClosed()).thenReturn(true);

        AgentProperties props = TestProps.create(Path.of("."), 1024, Duration.ofSeconds(5),
                Map.of("home-server", new SshHost("10.0.0.1", 2222, "tester", "/keys/id_ed25519")));
        AgentProperties small = new AgentProperties(props.orchestratorId(), props.agentId(), props.auth(),
                props.defaultModel(), props.models(), props.prompts(), props.loop(), props.modelCall(),
                props.history(), props.approval(), props.session(), props.workerCall(),
                new AgentProperties.Tools(400, ".", props.tools().file(), props.tools().ssh()), props.clientTools(),
                props.mcp(), props.workers());
        SshExecTool limited = new SshExecTool(small, json, () -> jsch);

        String result = limited.execute(args("{\"host\":\"home-server\",\"command\":\"x\"}"), ctx);
        assertThat(result.length()).isLessThanOrEqualTo(400);   // 역슬래시·줄바꿈 이스케이프로 길어져도 JSON이 잘리지 않음
        String stdout = json.readTree(result).get("stdout").asString();
        assertThat(stdout).startsWith("xxxx").contains("[truncated").endsWith("DEPLOY_DONE ok\n");
    }

    private JsonNode args(String s) {
        return json.readTree(s);
    }

    @Test
    void S2_금지_명령은_미리_확인에서_BLOCKED이고_실행할_때도_SSH에_연결하지_않음() throws Exception {
        JsonNode rm = args("{\"host\":\"home-server\",\"command\":\"sudo rm -rf /\"}");
        assertThatThrownBy(() -> tool.preview(rm, ctx)).isInstanceOf(ToolFailureException.class)
                .extracting(e -> ((ToolFailureException) e).code()).isEqualTo("BLOCKED");
        assertThatThrownBy(() -> tool.execute(rm, ctx)).isInstanceOf(ToolFailureException.class)
                .hasMessageStartingWith("절대 실행하지 않는 명령입니다: 루트·홈·시스템 폴더를 통째로 지우는 명령.");
        org.mockito.Mockito.verifyNoInteractions(jsch);
    }

    @Test
    void S2_위험_경고는_경고만_담은_미리보기이고_없으면_미리보기_없음() throws Exception {
        assertThat(tool.preview(args("{\"host\":\"home-server\",\"command\":\"sudo systemctl stop nginx\"}"), ctx))
                .hasValueSatisfying(p -> {
                    assertThat(p.diff()).isNull();
                    assertThat(p.warnings()).containsExactly("관리자 권한으로 실행합니다(sudo)", "서비스 중지(systemctl stop)");
                });
        assertThat(tool.preview(args("{\"host\":\"home-server\",\"command\":\"df -h\"}"), ctx)).isEmpty();
    }

    @Test
    void S3_파일을_서버에서_읽는_세션이면_잘린_출력_전체를_저장하고_아니면_저장하지_않음(
            @org.junit.jupiter.api.io.TempDir Path ws) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 2000; i++) {
            sb.append("line ").append(i).append('\n');
        }
        String output = sb.toString();
        when(channel.getErrStream()).thenAnswer(inv -> new ByteArrayInputStream(new byte[0]));
        when(channel.getInputStream()).thenAnswer(inv -> new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8)));
        when(channel.isClosed()).thenReturn(true);

        JsonNode saved = json.readTree(tool.execute(args("{\"host\":\"home-server\",\"command\":\"journalctl\"}"),
                new ToolContext("s1", ws, null, true)));
        String file = saved.get("output_file").asString();
        assertThat(file).matches("\\.pa/out/\\d{8}-\\d{6}-[0-9a-f]{4}\\.log");
        assertThat(saved.get("output_lines").asLong()).isEqualTo(2000);
        assertThat(java.nio.file.Files.readString(ws.resolve(file))).isEqualTo(output);
        assertThat(java.nio.file.Files.readString(ws.resolve(".pa/.gitignore"))).isEqualTo("*\n");

        JsonNode notSaved = json.readTree(tool.execute(args("{\"host\":\"home-server\",\"command\":\"journalctl\"}"),
                new ToolContext("s1", ws, null, false)));
        assertThat(notSaved.has("output_file")).isFalse();
        when(channel.getInputStream()).thenAnswer(inv -> new ByteArrayInputStream("short\n".getBytes(StandardCharsets.UTF_8)));
        JsonNode small = json.readTree(tool.execute(args("{\"host\":\"home-server\",\"command\":\"uptime\"}"),
                new ToolContext("s1", ws, null, true)));
        assertThat(small.has("output_file")).isFalse();
        try (var files = java.nio.file.Files.list(ws.resolve(".pa/out"))) {
            assertThat(files.count()).isEqualTo(1);
        }
    }
}
