package com.personalagent.tool.file.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.personalagent.config.AgentProperties;
import com.personalagent.tool.exception.ToolFailureException;

/** 작업 공간 기준 상대 경로를 실제 경로로 변환하고, 작업 공간 밖 접근(../, 절대 경로, 심볼릭 링크)을 차단한다. */
@Component
public class WorkspacePathResolver {

    private final Path root;

    @Autowired
    public WorkspacePathResolver(AgentProperties props) {
        this(Path.of(props.tools().workspaceRoot()));
    }

    public WorkspacePathResolver(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** 작업 공간 루트. */
    public Path root() {
        return root;
    }

    /** 작업 공간 안의 경로 → 표시용 상대 경로 ('/' 구분). */
    public String relative(Path path) {
        return root.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /** 상대 경로 → 작업 공간 안의 경로. 빈 문자열과 "."은 루트. */
    public Path resolve(String relativePath) {
        if (relativePath == null) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "path가 필요합니다");
        }
        Path rel;
        try {
            rel = Path.of(relativePath);
        } catch (InvalidPathException e) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "잘못된 경로입니다: " + relativePath);
        }
        if (rel.isAbsolute() || relativePath.startsWith("/") || relativePath.startsWith("\\")) {
            throw notAllowed(relativePath);
        }
        Path resolved = root.resolve(rel).normalize();
        if (!resolved.startsWith(root)) {
            throw notAllowed(relativePath);
        }
        checkRealPath(resolved, relativePath);
        return resolved;
    }

    /** 대상 또는 존재하는 가장 가까운 상위 경로의 실제 경로가 작업 공간 안인지 확인한다. */
    private void checkRealPath(Path resolved, String original) {
        Path realRoot = realRoot();
        Path existing = resolved;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            throw notAllowed(original);
        }
        try {
            if (!existing.toRealPath().startsWith(realRoot)) {
                throw notAllowed(original);
            }
        } catch (IOException e) {
            // 대상이 없는 곳을 가리키는 심볼릭 링크 등
            throw notAllowed(original);
        }
    }

    private Path realRoot() {
        try {
            Files.createDirectories(root);
            return root.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("작업 공간에 접근할 수 없습니다", e);
        }
    }

    private static ToolFailureException notAllowed(String path) {
        return new ToolFailureException("PATH_NOT_ALLOWED", "작업 공간 밖의 경로입니다: " + path);
    }
}
