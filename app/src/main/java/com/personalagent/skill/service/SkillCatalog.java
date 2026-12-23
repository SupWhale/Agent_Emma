package com.personalagent.skill.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import com.personalagent.config.AgentProperties;
import com.personalagent.skill.dto.Skill;
import com.personalagent.skill.dto.SkillSource;

/**
 * 스킬 읽기·해석·합치기 (docs/design/memory-skills-design.md 5장). 스킬은 작업 폴더의 {@code .agents/skills/<이름>/SKILL.md}이고,
 * YAML 머리말의 name(없으면 폴더 이름)·description(필수)·os(선택)와 본문으로 이뤄진다.
 */
@Component
public class SkillCatalog {

    private static final Logger log = LoggerFactory.getLogger(SkillCatalog.class);

    /** 작업 폴더 기준 스킬 폴더. */
    public static final String SKILLS_DIR = ".agents/skills";
    public static final String PROJECT = "프로젝트";
    public static final String SERVER = "서버";
    public static final int MAX_SKILLS = 50;
    public static final int MAX_SKILL_BYTES = 32 * 1024;
    public static final int MAX_TOTAL_BYTES = 256 * 1024;
    /** 프롬프트의 스킬 목록 최대 글자 수. */
    static final int INDEX_LIMIT = 1500;
    private static final int SHORT_DESCRIPTION = 50;
    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");

    private final Path workspaceRoot;

    public SkillCatalog(AgentProperties props) {
        this.workspaceRoot = Path.of(props.tools().workspaceRoot());
    }

    /** 서버 작업 공간의 스킬 원문 (폴더 이름순, 최대 MAX_SKILLS개, 하나 MAX_SKILL_BYTES 이하). */
    public List<SkillSource> serverSources() {
        Path dir = workspaceRoot.resolve(SKILLS_DIR);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<SkillSource> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(dir)) {
            for (Path d : dirs.filter(Files::isDirectory).sorted(Comparator.comparing(Path::toString)).toList()) {
                Path file = d.resolve("SKILL.md");
                if (out.size() >= MAX_SKILLS || !Files.isRegularFile(file) || Files.size(file) > MAX_SKILL_BYTES) {
                    continue;
                }
                out.add(new SkillSource(d.getFileName().toString(), Files.readString(file, StandardCharsets.UTF_8)));
            }
        } catch (IOException e) {
            log.warn("server skills not read: {}", e.toString());
        }
        return out;
    }

    /** 원문들을 해석한다. 형식이 맞지 않는 것은 건너뛴다. */
    public List<Skill> parse(List<SkillSource> sources, String origin) {
        List<Skill> out = new ArrayList<>();
        for (SkillSource s : sources) {
            parse(s, origin).ifPresent(out::add);
        }
        return out;
    }

    /** 원문 하나를 해석한다. 머리말이 없거나 name이 규칙에 맞지 않거나 description이 없으면 빈 값. */
    public static Optional<Skill> parse(SkillSource source, String origin) {
        String text = source.content() == null ? "" : source.content().replace("\r\n", "\n");
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        if (!text.startsWith("---\n")) {
            log.info("skill {} skipped: no front matter", source.dir());
            return Optional.empty();
        }
        int end = text.indexOf("\n---", 3);
        if (end < 0) {
            log.info("skill {} skipped: front matter not closed", source.dir());
            return Optional.empty();
        }
        Object front;
        try {
            front = new Yaml(new SafeConstructor(new LoaderOptions())).load(text.substring(4, end));
        } catch (RuntimeException e) {
            log.info("skill {} skipped: front matter is not YAML ({})", source.dir(), e.getMessage());
            return Optional.empty();
        }
        if (!(front instanceof Map<?, ?> map)) {
            return Optional.empty();
        }
        String name = string(map.get("name"));
        if (name == null || name.isBlank()) {
            name = source.dir();
        }
        String description = string(map.get("description"));
        if (name == null || !NAME.matcher(name).matches() || description == null || description.isBlank()) {
            log.info("skill {} skipped: name must match {} and description is required", source.dir(), NAME);
            return Optional.empty();
        }
        int bodyStart = text.indexOf('\n', end + 1);
        String body = bodyStart < 0 ? "" : text.substring(bodyStart + 1).strip();
        return Optional.of(new Skill(name, description.replaceAll("\\s+", " ").strip(), body, origin,
                SKILLS_DIR + "/" + source.dir(), osList(map.get("os"))));
    }

    private static String string(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static List<String> osList(Object o) {
        if (o == null) {
            return List.of();
        }
        List<Object> raw = o instanceof List<?> l ? new ArrayList<>(l) : List.of(o);
        List<String> out = new ArrayList<>();
        for (Object v : raw) {
            for (String part : String.valueOf(v).split("[,\\s]+")) {
                String os = normalizeOs(part);
                if (os != null && !out.contains(os)) {
                    out.add(os);
                }
            }
        }
        return out;
    }

    /** OS 이름을 windows·macos·linux로. 모르는 이름은 null. */
    public static String normalizeOs(String os) {
        if (os == null) {
            return null;
        }
        String s = os.strip().toLowerCase(Locale.ROOT);
        if (s.startsWith("win")) {
            return "windows";
        }
        if (s.equals("darwin") || s.startsWith("mac") || s.equals("osx")) {
            return "macos";
        }
        return s.equals("linux") ? "linux" : null;
    }

    /** 세션에서 쓸 스킬: PC(프로젝트) 스킬이 먼저, 같은 이름의 서버 스킬은 뺀다. OS가 맞지 않는 것도 뺀다. */
    public static List<Skill> merge(List<Skill> project, List<Skill> server, String os) {
        String normalized = normalizeOs(os);
        Map<String, Skill> byName = new LinkedHashMap<>();
        for (Skill s : project) {
            byName.putIfAbsent(s.name(), s);
        }
        for (Skill s : server) {
            byName.putIfAbsent(s.name(), s);
        }
        return byName.values().stream()
                .filter(s -> s.os().isEmpty() || normalized == null || s.os().contains(normalized))
                .limit(MAX_SKILLS).toList();
    }

    /** 프롬프트에 붙일 스킬 목록 (INDEX_LIMIT자). 넘으면 설명을 줄이고, 그래도 넘으면 이름만. */
    public static String index(List<Skill> skills) {
        if (skills.isEmpty()) {
            return "";
        }
        String head = "## 스킬 (해당하는 작업이면 먼저 skill_view로 절차를 읽고 따릅니다)\n";
        String full = head + lines(skills, Integer.MAX_VALUE);
        if (full.length() <= INDEX_LIMIT) {
            return full;
        }
        String shorter = head + lines(skills, SHORT_DESCRIPTION);
        if (shorter.length() <= INDEX_LIMIT) {
            return shorter;
        }
        StringBuilder names = new StringBuilder(head).append("- 이름: ");
        for (int i = 0; i < skills.size(); i++) {
            String next = (i == 0 ? "" : ", ") + skills.get(i).name();
            if (names.length() + next.length() + 2 > INDEX_LIMIT) {
                names.append(", …");
                break;
            }
            names.append(next);
        }
        return names.append('\n').toString();
    }

    private static String lines(List<Skill> skills, int descriptionChars) {
        StringBuilder sb = new StringBuilder();
        for (Skill s : skills) {
            String d = s.description().length() <= descriptionChars ? s.description()
                    : s.description().substring(0, descriptionChars) + "…";
            sb.append("- ").append(s.name()).append(": ").append(d).append(" (").append(s.origin()).append(")\n");
        }
        return sb.toString();
    }
}
