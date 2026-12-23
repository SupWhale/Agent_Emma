package com.personalagent.tool.support;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * 파일 내용의 구문 검사 (docs/design/tool-results-design.md 4.3). 서버는 .json만 본다(Python 검사는 pa에만 있음).
 * 주석이 있거나 JSONC 파일(tsconfig·jsconfig, .vscode 설정, devcontainer)이면 주석·끝의 쉼표를 허용한다. pa의 syntax.js와 같은 규칙.
 */
public final class SyntaxCheck {

    private static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern JSONC_FILE = Pattern.compile(
            "(^|[\\\\/])(tsconfig|jsconfig)[^\\\\/]*\\.json$|(^|[\\\\/])\\.vscode[\\\\/]|devcontainer\\.json$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TRAILING_COMMA = Pattern.compile(",(\\s*[}\\]])");

    private SyntaxCheck() {
    }

    /** 구문 오류 문장. 검사하지 않는 형식이거나 오류가 없으면 빈 값. */
    public static Optional<String> error(String file, String content) {
        if (file == null || !file.toLowerCase(Locale.ROOT).endsWith(".json")) {
            return Optional.empty();
        }
        String text = content.startsWith("﻿") ? content.substring(1) : content;
        Stripped stripped = stripComments(text);
        boolean jsonc = stripped.had() || JSONC_FILE.matcher(file).find();
        String parsed = jsonc ? TRAILING_COMMA.matcher(stripped.text()).replaceAll("$1") : text;
        if (parsed.isBlank()) {
            return Optional.of("JSON 구문 오류: 내용이 없습니다");
        }
        try {
            STRICT.readTree(parsed);
            return Optional.empty();
        } catch (JacksonException e) {
            TokenStreamLocation at = e.getLocation();
            String where = at == null ? "" : " (줄 " + at.getLineNr() + ", 열 " + at.getColumnNr() + ")";
            return Optional.of("JSON 구문 오류: " + e.getOriginalMessage() + where);
        }
    }

    private record Stripped(String text, boolean had) {}

    /** 주석을 뺀 JSON과 주석이 있었는지. 문자열 안은 그대로. */
    private static Stripped stripComments(String s) {
        StringBuilder out = new StringBuilder();
        boolean had = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                int j = i + 1;
                while (j < s.length() && s.charAt(j) != '"') {
                    j += s.charAt(j) == '\\' ? 2 : 1;
                }
                out.append(s, i, Math.min(j + 1, s.length()));
                i = j;
            } else if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '/') {
                while (i < s.length() && s.charAt(i) != '\n') {
                    i++;
                }
                out.append('\n');
                had = true;
            } else if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '*') {
                int end = s.indexOf("*/", i + 2);
                i = end < 0 ? s.length() : end + 1;
                had = true;
            } else {
                out.append(c);
            }
        }
        return new Stripped(out.toString(), had);
    }
}
