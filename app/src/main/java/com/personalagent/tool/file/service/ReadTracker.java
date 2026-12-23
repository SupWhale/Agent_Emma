package com.personalagent.tool.file.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 세션별로 엠마가 내용을 아는 파일: file_read로 전체를 읽었거나 엠마가 쓰거나 고친 파일 (docs/design/tool-results-design.md 4.2).
 * 그 뒤 수정 시각·크기가 바뀌면 모르는 것으로 본다. 세션은 최근 MAX_SESSIONS개까지만 기억한다.
 */
@Component
public class ReadTracker {

    static final int MAX_SESSIONS = 200;

    private final Map<String, Map<Path, String>> sessions = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Map<Path, String>> eldest) {
            return size() > MAX_SESSIONS;
        }
    };

    private static String stamp(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis() + ":" + Files.size(file);
        } catch (IOException e) {
            return null;
        }
    }

    private static Path key(Path file) {
        return file.toAbsolutePath().normalize();
    }

    public synchronized void record(String sessionId, Path file) {
        String s = stamp(file);
        if (s != null && sessionId != null) {
            sessions.computeIfAbsent(sessionId, k -> new HashMap<>()).put(key(file), s);
        }
    }

    public synchronized boolean isCurrent(String sessionId, Path file) {
        String s = stamp(file);
        Map<Path, String> known = sessionId == null ? null : sessions.get(sessionId);
        return s != null && known != null && s.equals(known.get(key(file)));
    }
}
