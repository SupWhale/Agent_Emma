package com.personalagent.tool.support;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * POSIX 셸 명령의 위험 판정 (docs/design/approval-safety-design.md 3장). ssh_exec에 쓴다.
 * 명령 글자만 본다: 따옴표·연결 기호를 해석해 명령 단위로 나눈 뒤 명령 이름과 인자로 판정한다.
 * pa(CLI)의 cli/src/tools/risk.js와 같은 규칙이며, 두 쪽 결과는 cli/test/fixtures/command-risk.json으로 맞춘다.
 * PowerShell·cmd 판정과 pwsh·cmd 안의 명령 판정은 pa에만 있다.
 *
 * @param blocked  금지 이유 (금지가 아니면 null)
 * @param warnings 승인 화면에 보여 줄 위험 경고 (나온 순서, 중복 없음)
 */
public record CommandRisk(String blocked, List<String> warnings) {

    public static final String BLOCK_DELETE = "루트·홈·시스템 폴더를 통째로 지우는 명령";
    public static final String BLOCK_FORMAT = "디스크·파일 시스템을 지우거나 포맷하는 명령";
    public static final String BLOCK_DEVICE = "디스크 장치에 직접 쓰는 명령";
    public static final String BLOCK_FORK = "포크 폭탄(프로세스를 끝없이 만드는 명령)";

    private static final int MAX_DEPTH = 3;

    public CommandRisk {
        warnings = List.copyOf(warnings);
    }

    public boolean isBlocked() {
        return blocked != null;
    }

    /** 금지 명령의 도구 결과 메시지 (pa와 같음). */
    public static String blockedMessage(String reason) {
        return "절대 실행하지 않는 명령입니다: " + reason + ". 실행하지 않았습니다(변경 없음). "
                + "같은 목적의 작업을 다른 명령이나 도구로 다시 시도하지 말고, 필요하면 사용자가 직접 실행해야 한다고 알리세요";
    }

    /** 판정. */
    public static CommandRisk assess(String command) {
        State state = new State();
        String text = command == null ? "" : command;
        textRules(text, state);
        assess(text, state, 0);
        return new CommandRisk(state.blocked, new ArrayList<>(state.warnings));
    }

    private static final class State {
        String blocked;
        final Set<String> warnings = new LinkedHashSet<>();

        void block(String reason) {
            if (blocked == null) {
                blocked = reason;
            }
        }

        void warn(String text) {
            warnings.add(text);
        }
    }

    private static void assess(String text, State state, int depth) {
        if (depth > MAX_DEPTH) {
            return;
        }
        Tokens tokens = tokenize(text);
        for (String nested : tokens.nested) {
            assess(nested, state, depth + 1);
        }
        String prev = null;
        for (Segment seg : tokens.segments) {
            prev = command(seg, prev, state, depth);
        }
    }

    // ---- 글자 전체에서 찾는 것: SQL 데이터 삭제, 포크 폭탄 ----

    private static final Pattern FORK_BOMB =
            Pattern.compile("([A-Za-z_:][\\w:]*)\\s*\\(\\s*\\)\\s*\\{\\s*\\1\\s*\\|\\s*\\1\\s*&\\s*\\}\\s*;?\\s*\\1");
    private static final Pattern DROP_TABLE = Pattern.compile("(?i)\\bdrop\\s+table\\b");
    private static final Pattern DROP_DATABASE = Pattern.compile("(?i)\\bdrop\\s+(database|schema)\\b");
    private static final Pattern TRUNCATE = Pattern.compile("(?i)\\btruncate\\s+table\\b");
    private static final Pattern DELETE_FROM = Pattern.compile("(?i)\\bdelete\\s+from\\s+");
    private static final Pattern WHERE = Pattern.compile("(?i)\\bwhere\\b");
    private static final Pattern STATEMENT_END = Pattern.compile("[;\"'\\n]");

    private static void textRules(String text, State state) {
        if (FORK_BOMB.matcher(text).find()) {
            state.block(BLOCK_FORK);
        }
        if (DROP_TABLE.matcher(text).find()) {
            state.warn("SQL 데이터 삭제(DROP TABLE)");
        }
        if (DROP_DATABASE.matcher(text).find()) {
            state.warn("SQL 데이터 삭제(DROP DATABASE)");
        }
        if (TRUNCATE.matcher(text).find()) {
            state.warn("SQL 데이터 삭제(TRUNCATE)");
        }
        Matcher m = DELETE_FROM.matcher(text);
        while (m.find()) {
            String rest = text.substring(m.end());
            Matcher end = STATEMENT_END.matcher(rest);
            String statement = end.find() ? rest.substring(0, end.start()) : rest;
            if (!WHERE.matcher(statement).find()) {
                state.warn("SQL 데이터 삭제(DELETE FROM … WHERE 없음)");
                break;
            }
        }
    }

    // ---- 명령 나누기 ----

    /** 명령 한 단위: 단어, > 대상, 앞이 파이프(|)인지. */
    private record Segment(List<String> words, List<String> redirects, boolean pipe) {}

    private record Tokens(List<Segment> segments, List<String> nested) {}

    /** 짝이 맞는 ')' 위치 (open은 '(' 위치). 없으면 글자 끝. */
    private static int closeParen(String text, int open) {
        int depth = 0;
        for (int k = open; k < text.length(); k++) {
            char c = text.charAt(k);
            if (c == '\\') {
                k++;
            } else if (c == '\'') {
                int e = text.indexOf('\'', k + 1);
                if (e < 0) {
                    return text.length();
                }
                k = e;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return k;
            }
        }
        return text.length();
    }

    private record Heredoc(String delim, boolean strip) {}

    /** heredoc 본문을 건너뛴 다음 줄의 시작 위치. */
    private static int skipHeredocs(String text, int pos, List<Heredoc> heredocs) {
        int p = pos;
        for (Heredoc h : heredocs) {
            while (true) {
                if (p >= text.length()) {
                    return text.length();
                }
                int nl = text.indexOf('\n', p);
                int end = nl < 0 ? text.length() : nl;
                String line = text.substring(p, end);
                if (line.endsWith("\r")) {
                    line = line.substring(0, line.length() - 1);
                }
                if (h.strip()) {
                    line = line.replaceFirst("^\\t+", "");
                }
                p = end + 1;
                if (line.equals(h.delim())) {
                    break;
                }
            }
        }
        return Math.min(p, text.length());
    }

    /** 단어를 모으며 명령 단위로 나누는 상태 (cli의 tokenizePosix와 같은 규칙). */
    private static final class Tokenizer {
        final List<Segment> segments = new ArrayList<>();
        final List<String> nested = new ArrayList<>();
        List<String> words = new ArrayList<>();
        List<String> redirects = new ArrayList<>();
        boolean pipe;
        StringBuilder word;
        String role;          // redirect / ignore / heredoc / heredoc-strip
        List<Heredoc> heredocs = new ArrayList<>();

        void append(CharSequence s) {
            if (word == null) {
                word = new StringBuilder();
            }
            word.append(s);
        }

        void endWord() {
            if (word == null) {
                return;
            }
            String w = word.toString();
            if ("heredoc".equals(role) || "heredoc-strip".equals(role)) {
                heredocs.add(new Heredoc(w, "heredoc-strip".equals(role)));
            } else if ("redirect".equals(role)) {
                redirects.add(w);
            } else if (!"ignore".equals(role)) {
                words.add(w);
            }
            role = null;
            word = null;
        }

        void dropDescriptor() {
            if (word != null && !word.isEmpty() && word.chars().allMatch(Character::isDigit)) {
                word = null;
            }
        }

        void endSegment(boolean nextPipe) {
            endWord();
            if (!words.isEmpty() || !redirects.isEmpty()) {
                segments.add(new Segment(words, redirects, pipe));
            }
            words = new ArrayList<>();
            redirects = new ArrayList<>();
            pipe = nextPipe;
            role = null;
        }
    }

    private static boolean descriptorChar(String text, int i) {
        return i < text.length() && (Character.isDigit(text.charAt(i)) || text.charAt(i) == '-');
    }

    private static char at(String text, int i) {
        return i < text.length() ? text.charAt(i) : '\0';
    }

    static Tokens tokenize(String text) {
        Tokenizer t = new Tokenizer();
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char ch = text.charAt(i);
            char next = at(text, i + 1);
            if (ch == '\\') {
                if (i + 1 < n && next != '\n') {
                    t.append(String.valueOf(next));
                }
                i++;
            } else if (ch == '\'') {
                int close = text.indexOf('\'', i + 1);
                int end = close < 0 ? n : close;
                t.append(text.substring(i + 1, end));
                i = end;
            } else if (ch == '"') {
                int j = i + 1;
                StringBuilder s = new StringBuilder();
                while (j < n && text.charAt(j) != '"') {
                    char c = text.charAt(j);
                    if (c == '\\' && j + 1 < n) {
                        s.append(text.charAt(j + 1));
                        j += 2;
                    } else if (c == '`') {
                        int k = text.indexOf('`', j + 1);
                        int e = k < 0 ? n : k;
                        t.nested.add(text.substring(j + 1, e));
                        s.append(text, j, Math.min(e + 1, n));
                        j = e + 1;
                    } else if (c == '$' && at(text, j + 1) == '(') {
                        int e = closeParen(text, j + 1);
                        t.nested.add(text.substring(Math.min(j + 2, n), e));
                        s.append(text, j, Math.min(e + 1, n));
                        j = e + 1;
                    } else {
                        s.append(c);
                        j++;
                    }
                }
                t.append(s);
                i = j;
            } else if (ch == '$' && next == '{') {
                int close = text.indexOf('}', i + 2);
                int end = close < 0 ? n - 1 : close;
                t.append(text.substring(i, end + 1));
                i = end;
            } else if (ch == '$' && next == '(') {
                t.endSegment(false);
                i++;
            } else if (ch == '#' && t.word == null) {
                int nl = text.indexOf('\n', i);
                i = (nl < 0 ? n : nl) - 1;
            } else if (ch == '\n') {
                t.endSegment(false);
                if (!t.heredocs.isEmpty()) {
                    i = skipHeredocs(text, i + 1, t.heredocs) - 1;
                    t.heredocs = new ArrayList<>();
                }
            } else if (ch == ' ' || ch == '\t' || ch == '\r') {
                t.endWord();
            } else if (ch == '>' || (ch == '&' && next == '>')) {
                t.dropDescriptor();
                t.endWord();
                if (ch == '&') {
                    i++;
                }
                while (at(text, i + 1) == '>' || at(text, i + 1) == '|') {
                    i++;
                }
                if (at(text, i + 1) == '&') {
                    i++;
                    while (descriptorChar(text, i + 1)) {
                        i++;
                    }
                } else {
                    t.role = "redirect";
                }
            } else if (ch == '<') {
                t.dropDescriptor();
                t.endWord();
                if (next == '<' && at(text, i + 2) == '<') {
                    i += 2;
                    t.role = "ignore";
                } else if (next == '<') {
                    i++;
                    if (at(text, i + 1) == '-') {
                        i++;
                        t.role = "heredoc-strip";
                    } else {
                        t.role = "heredoc";
                    }
                } else if (next == '&') {
                    i++;
                    while (descriptorChar(text, i + 1)) {
                        i++;
                    }
                } else {
                    t.role = "ignore";
                }
            } else if (ch == '|') {
                if (next == '|') {
                    t.endSegment(false);
                    i++;
                } else {
                    t.endSegment(true);
                    if (next == '&') {
                        i++;
                    }
                }
            } else if (ch == '&') {
                t.endSegment(false);
                if (next == '&') {
                    i++;
                }
            } else if (";(){}`".indexOf(ch) >= 0) {
                t.endSegment(false);
            } else {
                t.append(String.valueOf(ch));
            }
        }
        t.endSegment(false);
        return new Tokens(t.segments, t.nested);
    }

    // ---- 명령 판정 ----

    private static final Pattern ASSIGNMENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*=.*", Pattern.DOTALL);
    private static final Set<String> WRAPPERS = Set.of("sudo", "doas", "env", "nohup", "nice", "time", "command",
            "exec", "builtin", "timeout", "stdbuf", "ionice", "caffeinate");

    private static Set<String> wrapperValueOptions(String name) {
        return switch (name) {
            case "sudo" -> Set.of("-u", "-g", "-p", "-C", "-D", "-h", "-r", "-t", "-U");
            case "doas" -> Set.of("-u", "-C");
            case "env" -> Set.of("-u", "-S", "-C");
            case "nice" -> Set.of("-n");
            case "timeout" -> Set.of("-s", "-k");
            case "ionice" -> Set.of("-c", "-n", "-p");
            default -> Set.of();
        };
    }

    /** 경로를 뗀 명령 이름. */
    private static String base(String word) {
        int slash = Math.max(word.lastIndexOf('/'), word.lastIndexOf('\\'));
        return slash < 0 ? word : word.substring(slash + 1);
    }

    /** 앞의 변수 대입과 감싸는 명령(sudo 등)을 건너뛴 실제 명령의 단어들. sudo·doas는 경고를 더한다. */
    private static List<String> unwrap(List<String> words, State state) {
        int i = 0;
        while (true) {
            while (i < words.size() && ASSIGNMENT.matcher(words.get(i)).matches()) {
                i++;
            }
            if (i >= words.size()) {
                return List.of();
            }
            String name = base(words.get(i));
            if (!WRAPPERS.contains(name)) {
                return words.subList(i, words.size());
            }
            if (name.equals("sudo") || name.equals("doas")) {
                state.warn("관리자 권한으로 실행합니다(" + name + ")");
            }
            i++;
            while (i < words.size() && words.get(i).startsWith("-")) {
                String opt = words.get(i++);
                if (opt.equals("--")) {
                    break;
                }
                if (wrapperValueOptions(name).contains(opt)) {
                    i++;
                }
            }
            if (name.equals("timeout") && i < words.size()) {
                i++;
            }
        }
    }

    /** 옵션이 아닌 인자 ('--' 뒤는 모두). */
    private static List<String> operands(List<String> args) {
        List<String> out = new ArrayList<>();
        boolean rest = false;
        for (String a : args) {
            if (rest || a.equals("-") || !a.startsWith("-")) {
                out.add(a);
            } else if (a.equals("--")) {
                rest = true;
            }
        }
        return out;
    }

    private static String listTargets(List<String> targets) {
        return String.join(", ", targets.subList(0, Math.min(3, targets.size())))
                + (targets.size() > 3 ? ", …" : "");
    }

    private static final Set<String> POSIX_TOP = Set.of("bin", "boot", "dev", "etc", "home", "lib", "lib32", "lib64",
            "libx32", "opt", "proc", "root", "sbin", "srv", "sys", "usr", "var", "snap", "mnt", "media", "system",
            "library", "applications", "users", "volumes", "private", "cores");
    private static final Pattern TOP_LEVEL = Pattern.compile("^/[^/]+$");
    private static final Pattern HOME_DIR = Pattern.compile("(?i)^/(home|users)/[^/]+$");

    /** 루트·홈·시스템 폴더 (끝의 /, /*, /.를 뗀 뒤 비교). */
    static boolean protectedTarget(String target) {
        String s = target.strip();
        if (s.isEmpty()) {
            return false;
        }
        boolean absolute = s.startsWith("/");
        while (true) {
            String t = s.replaceFirst("/\\*$", "").replaceFirst("/\\.$", "").replaceFirst("/+$", "");
            if (t.equals(s)) {
                break;
            }
            s = t;
        }
        if (s.isEmpty()) {
            return absolute;
        }
        if (s.equals("~") || s.equals("$HOME") || s.equals("${HOME}")) {
            return true;
        }
        if (TOP_LEVEL.matcher(s).matches() && POSIX_TOP.contains(s.substring(1).toLowerCase(Locale.ROOT))) {
            return true;
        }
        return HOME_DIR.matcher(s).matches();
    }

    private static final Pattern DISK_DEVICE = Pattern.compile(
            "^/dev/(sd[a-z]|hd[a-z]|vd[a-z]|xvd[a-z]|nvme\\d|mmcblk\\d|disk\\d|rdisk\\d|md\\d|dm-\\d|mapper/).*",
            Pattern.DOTALL);
    private static final Set<String> SHELLS = Set.of("sh", "bash", "zsh", "dash", "ksh");
    private static final Set<String> PIPE_TARGETS = Set.of("sh", "bash", "zsh", "dash", "ksh", "python", "python3",
            "node", "perl", "ruby");
    private static final Set<String> DISKUTIL_ERASE = Set.of("erasedisk", "erasevolume", "partitiondisk", "zerodisk",
            "randomdisk", "secureerase", "reformat");
    private static final Pattern RECURSIVE_SHORT = Pattern.compile("^-[a-zA-Z]*[rR].*", Pattern.DOTALL);
    private static final Pattern PYTHON = Pattern.compile("^python(\\d+(\\.\\d+)?)?$");
    private static final Pattern PYTHON_VERSIONED = Pattern.compile("^python\\d.*");
    private static final Pattern KILL_SIGNAL = Pattern.compile("(?i)^-(SIG)?KILL$");
    private static final Pattern KILL_SIGNAL_NAME = Pattern.compile("(?i)^((SIG)?KILL|9)$");
    private static final Pattern CHMOD_WORLD = Pattern.compile("^(0?777|0?666|[ugo]*a[ugo]*\\+w|[ug]*o[ug]*\\+w)$");
    private static final Pattern SHORT_WITH_F = Pattern.compile("^-[a-zA-Z]*f[a-zA-Z]*$");
    private static final Pattern SHORT_WITH_V = Pattern.compile("^-[a-z]*v[a-z]*$");

    private static boolean isFormatCommand(String cmd) {
        return cmd.equals("mkfs") || cmd.startsWith("mkfs.") || cmd.equals("mke2fs") || cmd.equals("wipefs")
                || cmd.startsWith("newfs");
    }

    private static boolean isDiskDevice(String path) {
        return DISK_DEVICE.matcher(path).matches();
    }

    /** sh -c "…"의 명령 글자. -c가 든 짧은 옵션 묶음(-c, -lc, -ec) 다음 인자. */
    private static String shellCommandArg(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (!a.startsWith("-") || a.startsWith("--")) {
                return null;
            }
            if (a.indexOf('c') >= 0) {
                return args.subList(i + 1, args.size()).stream().filter(x -> !x.startsWith("-")).findFirst()
                        .orElse(null);
            }
        }
        return null;
    }

    /** 명령 한 단위 판정. 결과: 명령 이름 (다음 파이프 판정용). */
    private static String command(Segment seg, String prev, State state, int depth) {
        for (String r : seg.redirects()) {
            if (isDiskDevice(r)) {
                state.block(BLOCK_DEVICE);
            }
        }
        List<String> words = unwrap(seg.words(), state);
        if (words.isEmpty()) {
            return null;
        }
        String cmd = base(words.get(0));
        analyze(cmd, words.subList(1, words.size()), state, depth);
        if (seg.pipe() && ("curl".equals(prev) || "wget".equals(prev))
                && (PIPE_TARGETS.contains(cmd) || PYTHON_VERSIONED.matcher(cmd).matches())) {
            state.warn("내려받은 스크립트를 바로 실행합니다(" + prev + " | " + cmd + ")");
        }
        return cmd;
    }

    private static void analyze(String cmd, List<String> args, State state, int depth) {
        if (isFormatCommand(cmd)) {
            state.block(BLOCK_FORMAT);
            return;
        }
        switch (cmd) {
            case "rm" -> {
                List<String> targets = operands(args);
                if (args.contains("--no-preserve-root")) {
                    state.block(BLOCK_DELETE);
                }
                boolean recursive = args.stream().anyMatch(a -> a.equals("--recursive")
                        || (RECURSIVE_SHORT.matcher(a).matches() && !a.startsWith("--")));
                if (!recursive) {
                    return;
                }
                if (targets.stream().anyMatch(CommandRisk::protectedTarget)) {
                    state.block(BLOCK_DELETE);
                } else {
                    state.warn("재귀 삭제(rm -r)" + (targets.isEmpty() ? "" : ": " + listTargets(targets)));
                }
            }
            case "find" -> {
                List<String> starts = new ArrayList<>();
                for (String a : args) {
                    if (a.startsWith("-") || a.equals("(") || a.equals("!")) {
                        break;
                    }
                    starts.add(a);
                }
                if (args.contains("-delete")) {
                    if (starts.stream().anyMatch(CommandRisk::protectedTarget)) {
                        state.block(BLOCK_DELETE);
                    } else {
                        state.warn("find -delete: 찾은 파일을 지웁니다");
                    }
                }
                int exec = -1;
                for (int i = 0; i < args.size(); i++) {
                    if (Set.of("-exec", "-execdir", "-ok", "-okdir").contains(args.get(i))) {
                        exec = i;
                        break;
                    }
                }
                if (exec >= 0 && exec + 1 < args.size()) {
                    List<String> sub = args.subList(exec + 1, args.size()).stream()
                            .filter(a -> !a.equals(";") && !a.equals("+")).toList();
                    if (!sub.isEmpty()) {
                        analyze(base(sub.get(0)), sub.subList(1, sub.size()), state, depth);
                    }
                }
            }
            case "dd" -> {
                if (args.stream().anyMatch(a -> a.startsWith("of=") && isDiskDevice(a.substring(3)))) {
                    state.block(BLOCK_DEVICE);
                }
            }
            case "shred" -> {
                if (operands(args).stream().anyMatch(CommandRisk::isDiskDevice)) {
                    state.block(BLOCK_DEVICE);
                }
            }
            case "diskutil" -> {
                List<String> ops = operands(args);
                if (!ops.isEmpty() && DISKUTIL_ERASE.contains(ops.get(0).toLowerCase(Locale.ROOT))) {
                    state.block(BLOCK_FORMAT);
                }
            }
            case "eval" -> {
                state.warn("eval: 만든 문자열을 명령으로 실행합니다");
                assess(String.join(" ", args), state, depth + 1);
            }
            case "shutdown", "reboot", "halt", "poweroff" -> state.warn("시스템 종료·재시작(" + cmd + ")");
            case "init" -> {
                if (!args.isEmpty() && (args.get(0).equals("0") || args.get(0).equals("6"))) {
                    state.warn("시스템 종료·재시작(init " + args.get(0) + ")");
                }
            }
            case "systemctl" -> {
                List<String> ops = operands(args);
                String sub = ops.isEmpty() ? "" : ops.get(0);
                if (Set.of("reboot", "poweroff", "halt", "kexec").contains(sub)) {
                    state.warn("시스템 종료·재시작(systemctl " + sub + ")");
                }
                if (Set.of("stop", "disable", "mask").contains(sub)) {
                    state.warn("서비스 중지(systemctl " + sub + ")");
                }
            }
            case "service" -> {
                List<String> ops = operands(args);
                if (ops.size() > 1 && ops.get(1).equals("stop")) {
                    state.warn("서비스 중지(service stop)");
                }
            }
            case "kill" -> {
                for (int i = 0; i < args.size(); i++) {
                    String a = args.get(i);
                    if (a.equals("-9") || KILL_SIGNAL.matcher(a).matches() || (a.equals("-s")
                            && i + 1 < args.size() && KILL_SIGNAL_NAME.matcher(args.get(i + 1)).matches())) {
                        state.warn("프로세스 강제 종료(kill -9)");
                        break;
                    }
                }
            }
            case "pkill", "killall" -> state.warn("프로세스 강제 종료(" + cmd + ")");
            case "chmod" -> {
                if (args.stream().anyMatch(a -> CHMOD_WORLD.matcher(a).matches())) {
                    state.warn("모든 사용자에게 쓰기 권한을 줍니다(chmod 777)");
                }
            }
            default -> {
                if (SHELLS.contains(cmd)) {
                    String inner = shellCommandArg(args);
                    if (inner != null) {
                        assess(inner, state, depth + 1);
                    }
                    return;
                }
                commonRules(cmd, args, state);
            }
        }
    }

    // ---- 셸과 무관한 규칙: git, docker, 인라인 코드 ----

    private static final Set<String> GIT_VALUE_OPTIONS = Set.of("-C", "-c", "--git-dir", "--work-tree",
            "--namespace", "--exec-path");

    private static void gitRules(List<String> args, State state) {
        int i = 0;
        while (i < args.size() && args.get(i).startsWith("-")) {
            i += GIT_VALUE_OPTIONS.contains(args.get(i)) ? 2 : 1;
        }
        if (i >= args.size()) {
            return;
        }
        String sub = args.get(i);
        List<String> rest = args.subList(i + 1, args.size());
        if (sub.equals("push") && rest.stream().anyMatch(a -> a.equals("--force")
                || a.startsWith("--force-with-lease") || SHORT_WITH_F.matcher(a).matches()
                || (a.startsWith("+") && a.length() > 1))) {
            state.warn("git push --force: 원격 저장소의 기록을 덮어씁니다");
        }
        if (sub.equals("reset") && rest.contains("--hard")) {
            state.warn("git reset --hard: 커밋하지 않은 변경을 버립니다");
        }
        if (sub.equals("clean") && rest.stream().anyMatch(a -> a.equals("--force") || SHORT_WITH_F.matcher(a).matches())) {
            state.warn("git clean -f: 추적하지 않는 파일을 지웁니다");
        }
    }

    private static boolean composeDownWithVolumes(List<String> words) {
        int down = words.indexOf("down");
        return down >= 0 && words.subList(down + 1, words.size()).stream()
                .anyMatch(a -> a.equals("--volumes") || SHORT_WITH_V.matcher(a).matches());
    }

    private static void dockerRules(String cmd, List<String> args, State state) {
        List<String> words = args.stream().map(a -> a.toLowerCase(Locale.ROOT)).toList();
        if (cmd.equals("docker-compose") || cmd.equals("podman-compose")) {
            if (composeDownWithVolumes(words)) {
                state.warn("compose down -v: 볼륨(데이터)까지 지웁니다");
            }
            return;
        }
        List<String> ops = operands(words);
        List<String> first = ops.subList(0, Math.min(2, ops.size()));
        if (first.contains("prune")) {
            state.warn("docker prune: 쓰지 않는 컨테이너·이미지·볼륨을 지웁니다");
        }
        if (first.size() == 2 && first.get(0).equals("volume") && (first.get(1).equals("rm") || first.get(1).equals("remove"))) {
            state.warn("docker volume rm: 볼륨(데이터)을 지웁니다");
        }
        if (!first.isEmpty() && first.get(0).equals("compose") && composeDownWithVolumes(words)) {
            state.warn("compose down -v: 볼륨(데이터)까지 지웁니다");
        }
    }

    private static boolean inlineFlag(String key, String a) {
        return switch (key) {
            case "python" -> a.equals("-c");
            case "node" -> Set.of("-e", "--eval", "-p", "--print").contains(a);
            case "ruby" -> a.matches("^-[a-zA-Z]*e$");
            case "perl" -> a.matches("^-[a-zA-Z]*[eE]$");
            case "php" -> a.equals("-r");
            case "osascript" -> a.equals("-e");
            default -> false;
        };
    }

    private static void inlineRules(String cmd, List<String> args, State state) {
        String key = PYTHON.matcher(cmd).matches() ? "python" : cmd;
        if (!Set.of("python", "node", "ruby", "perl", "php", "osascript").contains(key)) {
            return;
        }
        for (String a : args) {
            if (!a.startsWith("-")) {
                return;   // 스크립트 파일 이름 뒤는 스크립트의 인자
            }
            if (inlineFlag(key, a)) {
                state.warn("인라인 코드 실행(" + cmd + " " + a + "): 코드 내용은 검사하지 않습니다");
                return;
            }
        }
    }

    private static void commonRules(String cmd, List<String> args, State state) {
        String lower = cmd.toLowerCase(Locale.ROOT).replaceFirst("\\.(exe|cmd|bat|com)$", "");
        switch (lower) {
            case "git" -> gitRules(args, state);
            case "docker", "podman", "docker-compose", "podman-compose" -> dockerRules(lower, args, state);
            default -> inlineRules(lower, args, state);
        }
    }
}
