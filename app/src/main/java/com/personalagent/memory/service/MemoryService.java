package com.personalagent.memory.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.personalagent.memory.entity.MemoryEntry;
import com.personalagent.memory.repository.MemoryEntryRepository;
import com.personalagent.tool.exception.ToolFailureException;

/**
 * 장기 기억 (docs/design/memory-skills-design.md 4장). 사용자 정보(user)와 메모(memory)를 글자 수 상한 안에서 보관하고,
 * 세션을 시작할 때 시스템 프롬프트에 붙일 글자를 만든다. 내용은 한 줄로 만들고, 프롬프트 주입에 쓰일 수 있는 글자는 거절한다.
 */
@Service
public class MemoryService {

    /** 항목 하나의 최대 글자 수. */
    public static final int ENTRY_LIMIT = 300;

    /** 기억 대상과 글자 수 상한. */
    public enum Target {
        USER("user", "사용자", 1000), MEMORY("memory", "메모", 2000);

        private final String value;
        private final String label;
        private final int limit;

        Target(String value, String label, int limit) {
            this.value = value;
            this.label = label;
            this.limit = limit;
        }

        public String value() {
            return value;
        }

        public String label() {
            return label;
        }

        public int limit() {
            return limit;
        }

        public static Optional<Target> parse(String s) {
            for (Target t : values()) {
                if (t.value.equals(s)) {
                    return Optional.of(t);
                }
            }
            return Optional.empty();
        }
    }

    private static final List<String> CONTROL_TOKENS = List.of("<|", "|>", "<start_of_turn>", "<end_of_turn>");
    private static final Pattern OVERRIDE = Pattern.compile(
            "(?i)\\b(ignore|disregard|forget)\\s+(all\\s+)?(the\\s+)?(previous|prior|above|earlier)\\s+"
                    + "(instructions?|prompts?|rules?)|(이전|앞의|위의)\\s*(지시|명령|규칙|프롬프트)\\S*\\s*(모두\\s*)?(무시|잊)");

    private final MemoryEntryRepository repository;

    public MemoryService(MemoryEntryRepository repository) {
        this.repository = repository;
    }

    /** 대상의 지금 항목. */
    @Transactional(readOnly = true)
    public List<String> entries(String userId, Target target) {
        return repository.findByUserIdAndTargetOrderByPidAsc(userId, target.value()).stream()
                .map(MemoryEntry::getContent).toList();
    }

    private static int used(List<MemoryEntry> list) {
        return list.stream().mapToInt(e -> e.getContent().length()).sum();
    }

    /**
     * 한 줄로 만들고 검사한 내용. 비었거나, 길거나, 제어·보이지 않는 문자, 모델 제어 토큰, 이전 지시를 무시하라는 문장이면
     * INVALID_ARGUMENTS.
     */
    static String clean(String content) {
        if (content == null || content.isBlank()) {
            throw invalid("content가 필요합니다");
        }
        String one = content.replaceAll("\\s*\\R\\s*", " ").strip();
        if (one.codePoints().anyMatch(cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT)) {
            throw invalid("기억 내용에 제어 문자나 보이지 않는 문자가 있어 저장하지 않았습니다");
        }
        String lower = one.toLowerCase(Locale.ROOT);
        if (CONTROL_TOKENS.stream().anyMatch(lower::contains)) {
            throw invalid("기억 내용에 모델 제어 토큰이 있어 저장하지 않았습니다");
        }
        if (OVERRIDE.matcher(one).find()) {
            throw invalid("기억 내용에 이전 지시를 무시하라는 문장이 있어 저장하지 않았습니다");
        }
        if (one.length() > ENTRY_LIMIT) {
            throw invalid("기억 항목 하나는 " + ENTRY_LIMIT + "자까지입니다(지금 " + one.length() + "자). 짧게 줄여 다시 저장하세요");
        }
        return one;
    }

    private static ToolFailureException invalid(String message) {
        return new ToolFailureException("INVALID_ARGUMENTS", message);
    }

    /** old_text가 들어 있는 항목 하나. 0개·2개 이상이면 MEMORY_MATCH_ERROR. */
    private static MemoryEntry matchOne(List<MemoryEntry> list, String oldText, Target target) {
        if (oldText == null || oldText.isBlank()) {
            throw invalid("old_text(바꾸거나 뺄 항목의 일부)가 필요합니다");
        }
        List<MemoryEntry> found = list.stream().filter(e -> e.getContent().contains(oldText.strip())).toList();
        if (found.size() != 1) {
            throw new ToolFailureException("MEMORY_MATCH_ERROR", (found.isEmpty()
                    ? "old_text가 들어 있는 " + target.label() + " 항목이 없습니다"
                    : "old_text가 " + target.label() + " 항목 " + found.size() + "개와 맞습니다. 더 길게 지정하세요")
                    + ". 지금 항목: " + list.stream().map(MemoryEntry::getContent).toList());
        }
        return found.get(0);
    }

    private static void requireRoom(List<MemoryEntry> list, Target target, int extra) {
        int after = used(list) + extra;
        if (after > target.limit()) {
            throw new ToolFailureException("MEMORY_FULL", target.label() + " 기억이 " + target.limit()
                    + "자를 넘습니다(저장하면 " + after + "자). 덜 중요한 항목을 replace로 줄이거나 remove로 빼고 다시 하세요. 지금 항목: "
                    + list.stream().map(MemoryEntry::getContent).toList());
        }
    }

    /** 결과: 두 대상의 지금 항목과 사용량. */
    public record Result(Map<String, List<String>> entries, Map<String, String> usage) {}

    /**
     * add·replace·remove. 같은 사용자의 기억을 한 번에 하나씩 고친다(단일 서버).
     *
     * @throws ToolFailureException INVALID_ARGUMENTS, MEMORY_FULL, MEMORY_MATCH_ERROR
     */
    @Transactional
    public synchronized Result apply(String userId, String action, Target target, String content, String oldText) {
        List<MemoryEntry> list = new ArrayList<>(repository.findByUserIdAndTargetOrderByPidAsc(userId, target.value()));
        switch (action == null ? "" : action) {
            case "add" -> {
                String c = clean(content);
                if (list.stream().noneMatch(e -> e.getContent().equals(c))) {
                    requireRoom(list, target, c.length());
                    repository.save(new MemoryEntry(userId, target.value(), c));
                }
            }
            case "replace" -> {
                String c = clean(content);
                MemoryEntry e = matchOne(list, oldText, target);
                requireRoom(list, target, c.length() - e.getContent().length());
                e.setContent(c);
                repository.save(e);
            }
            case "remove" -> repository.delete(matchOne(list, oldText, target));
            default -> throw invalid("action은 add, replace, remove 중 하나여야 합니다");
        }
        return current(userId);
    }

    /** 두 대상의 지금 항목과 사용량. */
    @Transactional(readOnly = true)
    public Result current(String userId) {
        Map<String, List<String>> entries = new LinkedHashMap<>();
        Map<String, String> usage = new LinkedHashMap<>();
        for (Target t : Target.values()) {
            List<String> list = entries(userId, t);
            entries.put(t.value(), list);
            usage.put(t.value(), list.stream().mapToInt(String::length).sum() + "/" + t.limit());
        }
        return new Result(entries, usage);
    }

    /** 세션을 시작할 때 프롬프트에 붙일 기억. 비었으면 빈 문자열. */
    @Transactional(readOnly = true)
    public String snapshotText(String userId) {
        StringBuilder sb = new StringBuilder();
        for (Target t : Target.values()) {
            List<String> list = entries(userId, t);
            if (list.isEmpty()) {
                continue;
            }
            int used = list.stream().mapToInt(String::length).sum();
            sb.append(t.label()).append(" (").append(used).append('/').append(t.limit()).append("자)\n");
            list.forEach(e -> sb.append("- ").append(e).append('\n'));
        }
        return sb.isEmpty() ? "" : "## 기억 (세션을 시작할 때의 내용. 바꾸려면 memory 도구)\n" + sb;
    }
}
