package com.personalagent.tool.dto;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * shell_exec·ssh_exec의 결과 {"exit_code", "stdout", "stderr"}. 종료 코드가 0이 아니어도 도구 오류가 아니라 정상 결과다.
 * 이전 버전 pa는 결과 전체를 앞부분만 남기고 잘라 JSON이 깨질 수 있어, 그때는 앞의 종료 코드만 읽는다(stdout·stderr는 null).
 * outputFile: 결과가 잘려 전체 출력을 저장한 파일 (작업 폴더 기준, docs/design/tool-results-design.md 3장). 없으면 null
 */
public record ShellResult(int exitCode, String stdout, String stderr, String outputFile) {

    public ShellResult(int exitCode, String stdout, String stderr) {
        this(exitCode, stdout, stderr, null);
    }

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final Pattern EXIT_CODE = Pattern.compile("^\\{\"exit_code\":(-?\\d{1,10})[,}]");

    /** 셸 결과면 그 내용. 도구 오류이거나 셸 결과 형식이 아니면 없음. */
    public static Optional<ShellResult> parse(String result) {
        if (result == null || !result.startsWith("{\"exit_code\"")) {
            return Optional.empty();
        }
        try {
            JsonNode node = MAPPER.readTree(result);
            JsonNode code = node == null ? null : node.get("exit_code");
            if (code != null && code.isIntegralNumber()) {
                return Optional.of(new ShellResult(code.asInt(), text(node, "stdout"), text(node, "stderr"),
                        text(node, "output_file")));
            }
        } catch (RuntimeException e) {
            // 잘려서 깨진 JSON: 아래에서 종료 코드만 읽는다
        }
        Matcher m = EXIT_CODE.matcher(result);
        if (m.find()) {
            try {
                return Optional.of(new ShellResult(Integer.parseInt(m.group(1)), null, null));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** 0이 아닌 종료 코드. */
    public boolean failed() {
        return exitCode != 0;
    }

    /** 출력 글자 수 (stdout + stderr, 받은 그대로). */
    public long outputChars() {
        return (stdout == null ? 0 : stdout.length()) + (stderr == null ? 0 : stderr.length());
    }

    /** 끝 줄 n개 (최대 maxChars, 넘으면 끝에서부터). 마지막 줄바꿈은 무시한다. */
    public static String lastLines(String text, int n, int maxChars) {
        if (text == null) {
            return null;
        }
        String s = text.replace("\r\n", "\n");
        if (s.endsWith("\n")) {
            s = s.substring(0, s.length() - 1);
        }
        if (n <= 0 || s.isEmpty()) {
            return "";
        }
        int from = 0;
        int pos = s.length();
        for (int i = 0; i < n; i++) {
            int nl = s.lastIndexOf('\n', pos - 1);
            if (nl < 0) {
                from = 0;
                break;
            }
            from = nl + 1;
            pos = nl;
        }
        String lines = s.substring(from);
        return lines.length() <= maxChars ? lines : lines.substring(lines.length() - maxChars);
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isString() ? v.asString() : null;
    }
}
