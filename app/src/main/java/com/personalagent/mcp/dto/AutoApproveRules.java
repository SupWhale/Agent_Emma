package com.personalagent.mcp.dto;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import com.personalagent.common.exception.AgentException;
import com.personalagent.common.exception.ErrorCode;
import com.personalagent.tool.dto.ToolPreview;

import tools.jackson.databind.JsonNode;

/**
 * run_task로 요청자가 이 작업 동안만 미리 승인한 범위.
 *
 * @param commands shell_exec·ssh_exec의 command가 이 중 하나와 글자 그대로 같으면(앞뒤 공백 무시) 승인
 * @param paths    file_write·file_edit의 path가 이 패턴 중 하나와 맞으면 승인. *: 경로 한 단계 안의 아무 글자,
 *                 **: 여러 단계, ?: 한 글자. '\'는 '/'로 본다
 * @param readOnly 작업 호스트가 읽기 전용으로 판정한 shell_exec를 승인
 * @param source   commands를 받은 run_task 입력 이름 (approve_commands 또는 commands). 승인 사유에 쓴다
 */
public record AutoApproveRules(List<String> commands, List<String> paths, boolean readOnly, String source) {

    static final int MAX_RULES = 20;
    static final int MAX_COMMAND_CHARS = 2000;
    static final int MAX_PATH_CHARS = 300;
    static final String APPROVE_COMMANDS = "approve_commands";
    static final String COMMANDS = "commands";

    public AutoApproveRules {
        commands = commands == null ? List.of() : List.copyOf(commands);
        paths = paths == null ? List.of() : List.copyOf(paths);
        source = source == null ? APPROVE_COMMANDS : source;
    }

    AutoApproveRules(List<String> commands, List<String> paths, boolean readOnly) {
        this(commands, paths, readOnly, APPROVE_COMMANDS);
    }

    /** 미리 승인한 것이 없음. */
    public static AutoApproveRules none() {
        return new AutoApproveRules(List.of(), List.of(), false);
    }

    /** commands(서버가 차례로 실행할 명령)를 승인 범위로 쓰는 규칙. 검증은 {@link #of}와 같다. */
    public static AutoApproveRules forCommands(List<String> commands, List<String> paths, boolean readOnly) {
        AutoApproveRules r = of(commands, paths, readOnly);
        return new AutoApproveRules(r.commands(), r.paths(), readOnly, COMMANDS);
    }

    /**
     * run_task 입력 검증 후 생성.
     *
     * @throws AgentException INVALID_ARGUMENT: 개수·길이 초과, 빈 값, 작업 폴더 밖을 가리키는 경로 패턴
     */
    public static AutoApproveRules of(List<String> commands, List<String> paths, boolean readOnly) {
        List<String> cmds = new ArrayList<>();
        for (String c : commands == null ? List.<String>of() : commands) {
            if (c == null || c.isBlank() || c.length() > MAX_COMMAND_CHARS) {
                throw invalid("명령은 각각 1~" + MAX_COMMAND_CHARS + "자여야 합니다 (approve_commands·commands)");
            }
            cmds.add(c.strip());
        }
        List<String> globs = new ArrayList<>();
        for (String p : paths == null ? List.<String>of() : paths) {
            String normalized = p == null || p.length() > MAX_PATH_CHARS ? null : normalize(p.strip());
            if (normalized == null || normalized.isEmpty()) {
                throw invalid("approve_paths는 작업 폴더 기준 상대 경로 패턴이어야 합니다(절대 경로·'..' 불가, "
                        + MAX_PATH_CHARS + "자 이하): " + p);
            }
            globs.add(normalized);
        }
        if (cmds.size() > MAX_RULES || globs.size() > MAX_RULES) {
            throw invalid("approve_commands·commands·approve_paths는 각각 최대 " + MAX_RULES + "개입니다");
        }
        return new AutoApproveRules(cmds, globs, readOnly);
    }

    /**
     * 이 도구 호출이 미리 승인한 범위에 드는지. 들면 승인 기록에 남길 사유.
     *
     * @param preview    미리 확인 결과 (읽기 전용 판정). 없으면 null
     * @param ignoreCase 경로를 대소문자 구분 없이 비교 (Windows 작업 호스트)
     * @param readOnlyAllowed 서버 설정에서 읽기 전용 자동 승인을 허용하는지
     */
    public Optional<String> match(String toolName, JsonNode args, ToolPreview preview, boolean ignoreCase,
                           boolean readOnlyAllowed) {
        switch (toolName) {
            case "shell_exec", "ssh_exec" -> {
                String command = text(args, "command");
                if (command != null && commands.contains(command.strip())) {
                    return Optional.of(source + "와 일치");
                }
                if ("shell_exec".equals(toolName) && readOnly && readOnlyAllowed && preview != null
                        && preview.isReadOnly()) {
                    return Optional.of("읽기 전용 명령 (approve_read_only, PC에서 판정)");
                }
            }
            case "file_write", "file_edit" -> {
                String path = text(args, "path");
                String normalized = path == null ? null : normalize(path.strip());
                if (normalized != null) {
                    for (String glob : paths) {
                        if (toRegex(glob, ignoreCase).matcher(normalized).matches()) {
                            return Optional.of("approve_paths와 일치: " + glob);
                        }
                    }
                }
            }
            default -> {
                // 다른 도구는 미리 승인할 수 없다
            }
        }
        return Optional.empty();
    }

    /** '/' 구분 상대 경로. 절대 경로·드라이브 문자·'..'가 있으면 null. */
    static String normalize(String path) {
        String p = path.replace('\\', '/').replaceAll("/+", "/");
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        p = p.replace("/./", "/");
        if (p.startsWith("/") || p.matches("^[A-Za-z]:.*") || Arrays.asList(p.split("/")).contains("..")) {
            return null;
        }
        return p;
    }

    static Pattern toRegex(String glob, boolean ignoreCase) {
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*' && i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                i++;
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                    i++;
                    re.append("(?:.*/)?");
                } else {
                    re.append(".*");
                }
            } else if (c == '*') {
                re.append("[^/]*");
            } else if (c == '?') {
                re.append("[^/]");
            } else {
                re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(re.toString(), ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
    }

    private static String text(JsonNode args, String field) {
        JsonNode v = args == null ? null : args.get(field);
        return v != null && v.isString() ? v.asString() : null;
    }

    private static AgentException invalid(String message) {
        return new AgentException(ErrorCode.INVALID_ARGUMENT, message);
    }
}
