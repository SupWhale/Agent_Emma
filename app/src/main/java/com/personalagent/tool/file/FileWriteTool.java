package com.personalagent.tool.file;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.personalagent.config.AgentProperties;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.dto.ToolPreview;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.file.service.ReadTracker;
import com.personalagent.tool.file.service.WorkspacePathResolver;
import com.personalagent.tool.support.SyntaxCheck;
import com.personalagent.tool.support.TextDiff;
import com.personalagent.tool.support.ToolArgs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 파일 쓰기 (덮어쓰기, append면 이어 쓰기). 상위 디렉터리가 없으면 만든다. 위험 도구.
 * 기존 파일 덮어쓰기는 이 세션에서 전체를 읽은 뒤에만 한다(NOT_READ, docs/design/tool-results-design.md 4.2).
 * JSON 파일은 쓰기 전에 검사해 미리보기에 경고하고, 결과에 syntax_error를 붙인다.
 */
@Component
public class FileWriteTool implements AgentTool {

    static final String NOT_READ_MESSAGE = "기존 파일을 덮어쓰기 전에 file_read로 파일 전체를 읽어야 합니다"
            + "(이 세션에서 읽지 않았거나, 일부만 읽었거나, 읽은 뒤 파일이 바뀌었습니다). "
            + "일부만 바꾸려면 file_edit를 쓰세요. 실행하지 않았습니다(변경 없음)";

    private final WorkspacePathResolver resolver;
    private final ReadTracker reads;
    private final ObjectMapper objectMapper;
    private final Duration timeout;
    private final long maxReadBytes;

    public FileWriteTool(WorkspacePathResolver resolver, ReadTracker reads, ObjectMapper objectMapper,
                         AgentProperties props) {
        this.resolver = resolver;
        this.reads = reads;
        this.objectMapper = objectMapper;
        this.timeout = props.tools().file().timeout();
        this.maxReadBytes = props.tools().file().maxReadBytes();
    }

    @Override
    public String name() {
        return "file_write";
    }

    @Override
    public String description() {
        return "작업 공간의 파일에 내용을 씁니다. 파일이 있으면 덮어쓰고(이 세션에서 file_read로 전체를 읽은 뒤에만), "
                + "상위 디렉터리가 없으면 만듭니다. append가 true면 기존 파일 끝에 이어 씁니다(긴 파일을 여러 번에 나눠 쓸 때).";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "path":{"type":"string","description":"작업 공간 기준 상대 경로"},
                  "content":{"type":"string","description":"파일 전체 내용 (append면 이어 쓸 내용)"},
                  "append":{"type":"boolean","description":"true면 기존 파일 끝에 이어 씀 (기본 false)"}
                },"required":["path","content"]}""";
    }

    @Override
    public boolean dangerous() {
        return true;
    }

    @Override
    public Duration timeout() {
        return timeout;
    }

    /** 기존 파일 덮어쓰기는 이 세션에서 전체를 읽은 뒤에만. */
    private void checkRead(Path file, boolean append, ToolContext ctx) {
        if (!append && Files.isRegularFile(file) && !reads.isCurrent(ctx.sessionId(), file)) {
            throw new ToolFailureException("NOT_READ", NOT_READ_MESSAGE);
        }
    }

    /** 새 파일이면 전체, 덮어쓰기·이어 쓰기면 기존 내용과의 diff를 보여 준다. 읽지 않은 파일 덮어쓰기는 NOT_READ. */
    @Override
    public Optional<ToolPreview> preview(JsonNode args, ToolContext ctx) throws Exception {
        Path file = target(args);
        String content = ToolArgs.requiredString(args, "content");
        boolean append = ToolArgs.optionalBoolean(args, "append", false);
        checkRead(file, append, ctx);
        String previous = null;
        if (Files.isRegularFile(file)) {
            if (Files.size(file) > maxReadBytes) {
                return Optional.of(new ToolPreview(null, false, List.of("기존 파일이 커서 diff를 만들지 않았습니다"), null));
            }
            previous = Files.readString(file, StandardCharsets.UTF_8);
        }
        String after = append && previous != null ? previous + content : content;
        String rel = resolver.relative(file);
        List<String> warnings = new ArrayList<>(TextDiff.writeWarnings(previous, content, append));
        SyntaxCheck.error(rel, after).ifPresent(e -> warnings.add("쓰면 " + e));
        return Optional.of(ToolPreview.ofDiff(TextDiff.unified(previous, after, rel), warnings));
    }

    @Override
    public String execute(JsonNode args, ToolContext ctx) throws Exception {
        Path file = target(args);
        String content = ToolArgs.requiredString(args, "content");
        boolean append = ToolArgs.optionalBoolean(args, "append", false);
        checkRead(file, append, ctx);
        boolean known = !Files.exists(file) || reads.isCurrent(ctx.sessionId(), file);
        Files.createDirectories(file.getParent());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        ObjectNode result = objectMapper.createObjectNode().put("written_bytes", bytes.length);
        String after = content;
        if (append) {
            Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            result.put("appended", true);
            after = Files.size(file) <= maxReadBytes ? Files.readString(file, StandardCharsets.UTF_8) : null;
        } else {
            Files.write(file, bytes);
        }
        if (!append || known) {
            reads.record(ctx.sessionId(), file);   // 엠마가 쓴 내용은 아는 것으로 본다
        }
        if (after != null) {
            SyntaxCheck.error(resolver.relative(file), after).ifPresent(e -> result.put("syntax_error", e));
        }
        return result.toString();
    }

    private Path target(JsonNode args) {
        Path file = resolver.resolve(ToolArgs.requiredString(args, "path"));
        if (file.equals(resolver.root()) || Files.isDirectory(file)) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "디렉터리에는 쓸 수 없습니다");
        }
        return file;
    }
}
