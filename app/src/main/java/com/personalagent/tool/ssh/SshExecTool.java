package com.personalagent.tool.ssh;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.personalagent.config.AgentProperties.SshHost;
import com.personalagent.config.AgentProperties;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.dto.ToolPreview;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.support.CommandRisk;
import com.personalagent.tool.support.OutputBuffer;
import com.personalagent.tool.support.OutputSpill;
import com.personalagent.tool.support.TextLimit;
import com.personalagent.tool.support.ToolArgs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 설정된 원격 호스트에서 SSH 명령을 실행한다. 위험 도구.
 * known_hosts로 호스트 키를 검증하고(StrictHostKeyChecking=yes), 인터럽트·타임아웃 시 채널과 세션을 즉시 끊는다.
 * 되돌릴 수 없는 명령({@link CommandRisk})은 승인 전 미리 확인에서 BLOCKED로 돌려주고, 실행할 때도 다시 막는다.
 * 이 세션의 file_read가 서버에서 실행되면 잘린 출력 전체를 작업 공간의 .pa/out/에 남기고 output_file로 알린다.
 */
@Component
public class SshExecTool implements AgentTool {

    private static final long POLL_MILLIS = 50;

    private final Map<String, SshHost> hosts;
    private final String knownHosts;
    private final Duration timeout;
    private final int maxOutputChars;
    private final ObjectMapper objectMapper;
    private final Supplier<JSch> jschFactory;

    @Autowired
    public SshExecTool(AgentProperties props, ObjectMapper objectMapper) {
        this(props, objectMapper, JSch::new);
    }

    /** JSch 생성 방식을 지정한다 (테스트용). */
    public SshExecTool(AgentProperties props, ObjectMapper objectMapper, Supplier<JSch> jschFactory) {
        this.hosts = props.tools().ssh().hosts();
        this.knownHosts = props.tools().ssh().knownHosts();
        this.timeout = props.tools().ssh().timeout();
        this.maxOutputChars = props.tools().maxOutputChars();
        this.objectMapper = objectMapper;
        this.jschFactory = jschFactory;
    }

    @Override
    public String name() {
        return "ssh_exec";
    }

    @Override
    public String description() {
        return "설정된 원격 서버에서 셸 명령을 실행합니다. 사용 가능한 host: " + String.join(", ", hosts.keySet())
                + ". 출력이 길어 잘리면 전체를 작업 공간에 저장하고 결과의 output_file로 알려 줍니다(file_read로 필요한 줄만 읽음).";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "host":{"type":"string","description":"호스트 별칭","enum":%s},
                  "command":{"type":"string","description":"실행할 명령"}
                },"required":["host","command"]}""".formatted(objectMapper.writeValueAsString(hosts.keySet()));
    }

    @Override
    public boolean dangerous() {
        return true;
    }

    @Override
    public Duration timeout() {
        return timeout;
    }

    /** 승인 전 미리 확인: 금지 명령이면 BLOCKED, 위험 경고가 있으면 경고만 담은 미리보기. */
    @Override
    public Optional<ToolPreview> preview(JsonNode args, ToolContext ctx) {
        CommandRisk risk = risk(ToolArgs.requiredString(args, "command"));
        return risk.warnings().isEmpty() ? Optional.empty() : Optional.of(ToolPreview.ofWarnings(risk.warnings()));
    }

    /** 위험 판정. 금지 명령이면 BLOCKED. */
    private static CommandRisk risk(String command) {
        CommandRisk risk = CommandRisk.assess(command);
        if (risk.isBlocked()) {
            throw new ToolFailureException("BLOCKED", CommandRisk.blockedMessage(risk.blocked()));
        }
        return risk;
    }

    @Override
    public String execute(JsonNode args, ToolContext ctx) throws Exception {
        String alias = ToolArgs.requiredString(args, "host");
        String command = ToolArgs.requiredString(args, "command");
        risk(command);
        SshHost host = hosts.get(alias);
        if (host == null) {
            throw new ToolFailureException("HOST_NOT_ALLOWED", "허용되지 않은 호스트입니다: " + alias);
        }

        int connectTimeout = (int) Math.min(Integer.MAX_VALUE, timeout.toMillis());
        Session session = null;
        ChannelExec channel = null;
        OutputSpill spill = ctx.filesOnServer() ? new OutputSpill(ctx.workspaceRoot()) : null;
        try {
            JSch jsch = jschFactory.get();
            jsch.setKnownHosts(knownHosts);
            jsch.addIdentity(host.privateKey());
            session = jsch.getSession(host.username(), host.hostname(), host.port());
            session.setConfig("StrictHostKeyChecking", "yes");
            session.connect(connectTimeout);

            channel = (ChannelExec) session.openChannel("exec");
            channel.setCommand(command);
            channel.setInputStream(null);
            InputStream stdout = channel.getInputStream();
            InputStream stderr = channel.getErrStream();
            channel.connect(connectTimeout);

            // 두 출력 모두 결과 한도 전체까지 보관하고, 결과를 만들 때 한도 안에서 나눈다
            OutputBuffer out = new OutputBuffer(maxOutputChars);
            OutputBuffer err = new OutputBuffer(maxOutputChars);
            byte[] chunk = new byte[8192];
            while (true) {
                drain(stdout, out, spill, chunk);
                drain(stderr, err, spill, chunk);
                if (channel.isClosed() && stdout.available() == 0 && stderr.available() == 0) {
                    break;
                }
                Thread.sleep(POLL_MILLIS);   // 인터럽트(타임아웃 포함) 시 InterruptedException → finally에서 정리
            }
            int exitCode = channel.getExitStatus();
            boolean cut = out.dropped() || err.dropped()
                    || render(exitCode, out, err, Integer.MAX_VALUE, Integer.MAX_VALUE, null).length() > maxOutputChars;
            OutputSpill.Saved saved = spill == null ? null : spill.finish(cut);
            spill = null;
            return TextLimit.fit((o, e) -> render(exitCode, out, err, o, e, saved), out.length(), err.length(),
                    maxOutputChars);
        } finally {
            if (spill != null) {
                spill.discard();   // 시간 초과·중단·실패면 저장하지 않는다
            }
            if (channel != null) {
                channel.disconnect();
            }
            if (session != null) {
                session.disconnect();
            }
        }
    }

    private String render(int exitCode, OutputBuffer out, OutputBuffer err, int outChars, int errChars,
                          OutputSpill.Saved saved) {
        ObjectNode node = objectMapper.createObjectNode()
                .put("exit_code", exitCode)
                .put("stdout", out.text(outChars))
                .put("stderr", err.text(errChars));
        if (saved != null) {
            node.put("output_file", saved.file()).put("output_lines", saved.lines());
        }
        return node.toString();
    }

    private static void drain(InputStream in, OutputBuffer buf, OutputSpill spill, byte[] chunk) throws IOException {
        while (in.available() > 0) {
            int n = in.read(chunk, 0, Math.min(chunk.length, in.available()));
            if (n <= 0) {
                return;
            }
            buf.write(chunk, 0, n);
            if (spill != null) {
                spill.write(chunk, 0, n);
            }
        }
    }
}
