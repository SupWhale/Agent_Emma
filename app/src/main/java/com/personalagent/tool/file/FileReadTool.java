package com.personalagent.tool.file;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.springframework.stereotype.Component;

import com.personalagent.config.AgentProperties;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.file.service.ReadTracker;
import com.personalagent.tool.file.service.WorkspacePathResolver;
import com.personalagent.tool.file.support.FileWindow;
import com.personalagent.tool.support.ToolArgs;

import tools.jackson.databind.JsonNode;

/**
 * 파일을 UTF-8로 읽는다. 줄 범위를 지정할 수 있다. 결과 한도 안에서 줄 단위로 담고, 일부만 담았으면 끝에
 * 전체 줄 수와 이어 읽을 위치를 붙인다({@link FileWindow}). 파일 전체를 돌려줬으면 읽은 것으로 기록한다(덮어쓰기 확인).
 */
@Component
public class FileReadTool implements AgentTool {

    private final WorkspacePathResolver resolver;
    private final ReadTracker reads;
    private final Duration timeout;
    private final int budget;

    public FileReadTool(WorkspacePathResolver resolver, ReadTracker reads, AgentProperties props) {
        this.resolver = resolver;
        this.reads = reads;
        this.timeout = props.tools().file().timeout();
        this.budget = Math.max(1, props.tools().maxOutputChars() - FileWindow.NOTE_RESERVE);
    }

    @Override
    public String name() {
        return "file_read";
    }

    @Override
    public String description() {
        return "작업 공간의 파일을 UTF-8 텍스트로 읽습니다. offset_line, limit_lines로 줄 범위를 지정할 수 있습니다. "
                + "결과 한도를 넘으면 앞부분만 보이고, 끝에 전체 줄 수와 이어 읽을 offset_line을 알려 줍니다.";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "path":{"type":"string","description":"작업 공간 기준 상대 경로"},
                  "offset_line":{"type":"integer","description":"읽기 시작 줄 (1부터)"},
                  "limit_lines":{"type":"integer","description":"읽을 줄 수"}
                },"required":["path"]}""";
    }

    @Override
    public boolean dangerous() {
        return false;
    }

    @Override
    public Duration timeout() {
        return timeout;
    }

    @Override
    public String execute(JsonNode args, ToolContext ctx) throws Exception {
        Path file = resolver.resolve(ToolArgs.requiredString(args, "path"));
        Integer offset = ToolArgs.optionalPositiveInt(args, "offset_line");
        Integer limit = ToolArgs.optionalPositiveInt(args, "limit_lines");
        if (!Files.exists(file)) {
            throw new ToolFailureException("FILE_NOT_FOUND", "파일이 없습니다");
        }
        if (Files.isDirectory(file)) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "디렉터리입니다. file_list를 사용하세요");
        }
        FileWindow.Result r = FileWindow.read(file, offset == null ? 1 : offset, limit, budget);
        if (r.full()) {
            reads.record(ctx.sessionId(), file);
        }
        return r.text();
    }
}
