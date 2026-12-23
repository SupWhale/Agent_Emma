package com.personalagent.tool.file;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.personalagent.config.AgentProperties;
import com.personalagent.tool.AgentTool;
import com.personalagent.tool.dto.ToolContext;
import com.personalagent.tool.exception.ToolFailureException;
import com.personalagent.tool.file.service.WorkspacePathResolver;
import com.personalagent.tool.support.ToolArgs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/** 디렉터리 항목 나열 (1단계). */
@Component
public class FileListTool implements AgentTool {

    private final WorkspacePathResolver resolver;
    private final ObjectMapper objectMapper;
    private final Duration timeout;

    public FileListTool(WorkspacePathResolver resolver, ObjectMapper objectMapper, AgentProperties props) {
        this.resolver = resolver;
        this.objectMapper = objectMapper;
        this.timeout = props.tools().file().timeout();
    }

    @Override
    public String name() {
        return "file_list";
    }

    @Override
    public String description() {
        return "작업 공간의 디렉터리 항목(파일·디렉터리)을 1단계만 나열합니다.";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "path":{"type":"string","description":"작업 공간 기준 상대 경로. 기본값 \\".\\""}
                }}""";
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
        Path dir = resolver.resolve(ToolArgs.optionalString(args, "path", "."));
        if (!Files.exists(dir)) {
            throw new ToolFailureException("FILE_NOT_FOUND", "경로가 없습니다");
        }
        if (!Files.isDirectory(dir)) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "디렉터리가 아닙니다");
        }
        List<Path> entries;
        try (Stream<Path> s = Files.list(dir)) {
            entries = s.sorted().toList();
        }
        ArrayNode result = objectMapper.createArrayNode();
        for (Path p : entries) {
            boolean isDir = Files.isDirectory(p);
            result.addObject()
                    .put("name", p.getFileName().toString())
                    .put("type", isDir ? "dir" : "file")
                    .put("size", isDir ? 0 : Files.size(p));
        }
        return result.toString();
    }
}
