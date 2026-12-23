package com.personalagent.tool.file;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import com.personalagent.tool.file.support.EditMatch;
import com.personalagent.tool.support.SyntaxCheck;
import com.personalagent.tool.support.TextDiff;
import com.personalagent.tool.support.ToolArgs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * old_str을 new_str로 치환한다. 위험 도구. 정확히 1회 일치해야 하고, 정확히 같은 곳이 없으면 줄 끝 공백·일정한 들여쓰기
 * 차이만 다른 곳이 1곳일 때 그곳에 맞춘다({@link EditMatch}). CRLF 파일은 LF로 맞춘 뒤 CRLF로 저장한다(pa와 같음).
 * old_str 대신 insert_after·insert_before를 주면 기준 줄 다음·앞에 new_str을 줄 단위로 넣기만 한다(기존 줄을 다시 적지 않아도 됨).
 * 결과에는 적용한 줄 번호, 공백을 무시했으면 matched·diff, JSON이면 구문 오류를 담는다.
 */
@Component
public class FileEditTool implements AgentTool {

    /** 결과에 넣는 diff의 최대 길이 (공백을 무시하고 맞췄을 때). */
    static final int RESULT_DIFF_CHARS = 2000;

    private final WorkspacePathResolver resolver;
    private final ReadTracker reads;
    private final ObjectMapper objectMapper;
    private final Duration timeout;
    private final long maxReadBytes;

    public FileEditTool(WorkspacePathResolver resolver, ReadTracker reads, ObjectMapper objectMapper,
                        AgentProperties props) {
        this.resolver = resolver;
        this.reads = reads;
        this.objectMapper = objectMapper;
        this.timeout = props.tools().file().timeout();
        this.maxReadBytes = props.tools().file().maxReadBytes();
    }

    @Override
    public String name() {
        return "file_edit";
    }

    @Override
    public String description() {
        return DESCRIPTION;
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "path":{"type":"string","description":"작업 공간 기준 상대 경로"},
                  %s
                },"required":["path","new_str"]}""".formatted(EDIT_PROPERTIES);
    }

    /** file_edit 설명. pa에서 실행하는 file_edit(ClientToolCatalog)도 같은 문장을 쓴다. */
    public static final String DESCRIPTION = "파일에서 old_str과 일치하는 부분을 new_str로 바꿉니다. 정확히 1회 일치해야 하며, "
            + "정확히 같은 곳이 없으면 줄 끝 공백·들여쓰기만 다른 곳이 1곳일 때 그곳에 맞춥니다. 2곳 이상이거나 없으면 실패합니다. "
            + "기존 줄은 그대로 두고 새 줄만 넣을 때는 old_str 대신 insert_after(그 줄 바로 다음에 넣음)나 "
            + "insert_before(그 줄 바로 앞에 넣음)에 기준 줄을 주고, new_str에는 넣을 줄만 씁니다.";

    /** path를 뺀 입력 항목. pa의 file_edit(ClientToolCatalog)도 같다. */
    public static final String EDIT_PROPERTIES = """
            "old_str":{"type":"string","description":"바꿀 기존 문자열 (파일 안에서 유일해야 함). 줄을 넣기만 할 때는 쓰지 않음"},
              "new_str":{"type":"string","description":"새 문자열. insert_after·insert_before와 쓰면 넣을 줄"},
              "insert_after":{"type":"string","description":"이 문자열이 있는 줄 바로 다음에 new_str을 넣음 (파일 안에서 유일해야 함, 기존 줄은 그대로)"},
              "insert_before":{"type":"string","description":"이 문자열이 있는 줄 바로 앞에 new_str을 넣음 (파일 안에서 유일해야 함, 기존 줄은 그대로)"}""";

    @Override
    public boolean dangerous() {
        return true;
    }

    @Override
    public Duration timeout() {
        return timeout;
    }

    /** 수정 계획: 미리보기와 실행이 같은 판단을 쓰도록 분리. text는 LF로 맞춘 내용. insert면 끼워 넣기. */
    private record Plan(Path file, String text, boolean crlf, EditMatch match, boolean insert) {}

    private static String lf(String s) {
        return s.replace("\r\n", "\n");
    }

    private Plan plan(JsonNode args) throws java.io.IOException {
        Path file = resolver.resolve(ToolArgs.requiredString(args, "path"));
        // 빈 문자열은 주지 않은 것으로 본다 (모든 항목을 채워 보내는 모델이 있음)
        String after = ToolArgs.optionalString(args, "insert_after", "");
        String before = ToolArgs.optionalString(args, "insert_before", "");
        boolean insert = !after.isEmpty() || !before.isEmpty();
        if (!after.isEmpty() && !before.isEmpty()) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "insert_after와 insert_before는 함께 쓸 수 없습니다. 하나만 주세요");
        }
        String oldStr = insert ? ToolArgs.optionalString(args, "old_str", "") : ToolArgs.requiredString(args, "old_str");
        if (insert && !oldStr.isEmpty()) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "old_str과 insert_after·insert_before는 함께 쓸 수 없습니다. "
                    + "바꿀 때는 old_str, 줄을 넣기만 할 때는 insert_after나 insert_before 하나만 주세요");
        }
        String newStr = ToolArgs.requiredString(args, "new_str");
        if (!insert && oldStr.isEmpty()) {
            throw new ToolFailureException("INVALID_ARGUMENTS", "old_str은 비어 있을 수 없습니다");
        }
        if (!Files.isRegularFile(file)) {
            throw new ToolFailureException("FILE_NOT_FOUND", "파일이 없습니다");
        }
        if (Files.size(file) > maxReadBytes) {
            throw new ToolFailureException("FILE_TOO_LARGE", "파일이 최대 크기를 넘습니다");
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        String text = lf(raw);
        EditMatch match = insert
                ? EditMatch.insert(text, lf(after.isEmpty() ? before : after), lf(newStr), !after.isEmpty())
                : EditMatch.find(text, lf(oldStr), lf(newStr));
        return new Plan(file, text, raw.contains("\r\n"), match, insert);
    }

    /** old_str(끼워 넣기면 기준 문자열)을 맞출 수 있는지 확인하고, 바뀔 내용을 diff로 보여 준다. */
    @Override
    public Optional<ToolPreview> preview(JsonNode args, ToolContext ctx) throws Exception {
        Plan p = plan(args);
        EditMatch m = p.match();
        String rel = resolver.relative(p.file());
        List<String> warnings = new ArrayList<>();
        if (m.warning() != null) {
            warnings.add(m.warning());
        }
        warnings.addAll(TextDiff.editWarnings(p.text(), m.first(), m.oldStr(), m.newStr()));
        SyntaxCheck.error(rel, m.updated()).ifPresent(e -> warnings.add("쓰면 " + e));
        return Optional.of(ToolPreview.ofDiff(TextDiff.unified(p.text(), m.updated(), rel), warnings));
    }

    @Override
    public String execute(JsonNode args, ToolContext ctx) throws Exception {
        Plan p = plan(args);
        EditMatch m = p.match();
        Files.writeString(p.file(), p.crlf() ? m.updated().replace("\n", "\r\n") : m.updated(), StandardCharsets.UTF_8);
        reads.record(ctx.sessionId(), p.file());   // 엠마가 고친 내용은 아는 것으로 본다
        String rel = resolver.relative(p.file());
        // 넣은 글은 줄마다 줄바꿈이 하나씩이다 (줄바꿈 없이 끝나는 파일 끝이면 앞에 하나)
        ObjectNode result = p.insert()
                ? objectMapper.createObjectNode().put("inserted", m.newStr().chars().filter(c -> c == '\n').count())
                : objectMapper.createObjectNode().put("replaced", 1);
        result.put("line", m.line());
        if (EditMatch.WHITESPACE.equals(m.mode())) {
            String diff = TextDiff.unified(p.text(), m.updated(), rel);
            result.put("matched", EditMatch.WHITESPACE)
                    .put("diff", diff.length() <= RESULT_DIFF_CHARS ? diff : diff.substring(0, RESULT_DIFF_CHARS) + "\n...");
        }
        SyntaxCheck.error(rel, m.updated()).ifPresent(e -> result.put("syntax_error", e));
        return result.toString();
    }
}
