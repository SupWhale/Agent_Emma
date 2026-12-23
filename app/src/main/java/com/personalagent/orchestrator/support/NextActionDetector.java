package com.personalagent.orchestrator.support;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 도구 호출 없이 끝난 답이 "다음에 할 일"을 말만 하고 끝났는지 판단한다 (예: "먼저 main.js의 내용을 확인하겠습니다.").
 * 이런 답은 작업을 마친 것이 아니라 모델이 도구 호출을 빠뜨린 것이라 AgentLoop가 다시 묻는다
 * (chat 122·114·83에서 사용자가 매번 "진행해"를 보내야 했음). 코드 블록을 뺀 마지막 두 문장만 본다.
 * 사용자에게 묻는 답({@link ChangeClaimDetector#asksUser}), 조건부 제안("원하시면 …해 드리겠습니다"),
 * 앞으로의 약속("앞으로 …하겠습니다"), 행동이 아닌 말("좋겠습니다", "알겠습니다", "되겠습니다")은 해당 없다.
 */
public final class NextActionDetector {

    /** 몇 문장을 보는지. 예고 뒤에 괄호 설명 한 문장이 붙는 경우가 있다 ("읽어볼게요. (현재는 앞부분만 읽었습니다.)"). */
    static final int TAIL_SENTENCES = 2;

    /** 코드 블록 (닫는 표시가 없으면 끝까지). */
    private static final Pattern CODE_BLOCK = Pattern.compile("```.*?(```|\\z)", Pattern.DOTALL);

    /** 문장 경계: 줄바꿈, 또는 문장 부호 뒤의 공백. */
    private static final Pattern SENTENCE_BREAK = Pattern.compile("\\n+|(?<=[.!?。])\\s+");

    /** 문장 끝의 부호·마크다운·닫는 괄호·이모지. */
    private static final Pattern TRAILING = Pattern.compile("[\\s\\p{Punct}…。」』\\p{So}\\x{FE0F}]+$");

    /** "~하겠습니다", "~볼게요" 같은 예고로 끝나는 문장. */
    private static final Pattern KOREAN = Pattern.compile("(겠습니다|겠어요|(할|볼|을|를|드릴|만들|쓸)게요)$");

    /** 행동 예고가 아닌 "겠" (좋겠습니다, 알겠습니다, 모르겠습니다, 하지 않겠습니다, 할 수 있겠습니다, 되겠습니다, 기억하겠습니다 …). */
    private static final Pattern NOT_ACTION = Pattern.compile("(좋|알|모르|감사하|않|없|있|같|되|싶|기억하|명심하)겠");

    /** 조건부 제안이나 앞으로의 약속, 동의("네, 그렇게 하겠습니다"). */
    private static final Pattern NOT_NOW = Pattern.compile("시면|다면|필요하면|원하면|있으면|앞으로|그렇게\\s?하겠");

    /** "I'll …", "Let me …" (Let me know 제외). */
    private static final Pattern ENGLISH = Pattern.compile(
            "^(now|next|first|then)?,?\\s*(i['’]ll|i will|let me(?!\\s+know)|i['’]m going to)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern ENGLISH_NOT_NOW = Pattern.compile("\\bif\\b|\\bfrom now on\\b|\\bremember\\b|\\bin mind\\b",
            Pattern.CASE_INSENSITIVE);

    private NextActionDetector() {
    }

    /** 마지막 두 문장 중 하나가 바로 다음 행동을 예고하고, 그 두 문장이 사용자에게 묻는 말이 아니면 true. */
    public static boolean announcesNextAction(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        List<String> tail = lastSentences(text);
        if (ChangeClaimDetector.asksUser(String.join(" ", tail))) {
            return false;
        }
        return tail.stream().anyMatch(NextActionDetector::announces);
    }

    /** 코드 블록을 뺀 마지막 TAIL_SENTENCES개 문장 (끝의 부호를 지운 것). */
    static List<String> lastSentences(String text) {
        String prose = CODE_BLOCK.matcher(text).replaceAll("\n");
        List<String> sentences = Arrays.stream(SENTENCE_BREAK.split(prose))
                .map(s -> TRAILING.matcher(s.strip()).replaceAll(""))
                .filter(s -> !s.isBlank())
                .toList();
        return sentences.subList(Math.max(0, sentences.size() - TAIL_SENTENCES), sentences.size());
    }

    private static boolean announces(String sentence) {
        if (KOREAN.matcher(sentence).find()) {
            return !NOT_ACTION.matcher(sentence).find() && !NOT_NOW.matcher(sentence).find();
        }
        return ENGLISH.matcher(sentence).find() && !ENGLISH_NOT_NOW.matcher(sentence).find();
    }
}
