package com.personalagent.orchestrator.support;

import java.util.regex.Pattern;

/**
 * 답변이 "변경을 완료했다"고 말하는지 판단한다 (과거·완료형만; "수정하겠습니다", "수정해야 합니다"는 해당 없음).
 * 변경 도구가 실행되지 않았는데 이렇게 말하면 AgentLoop가 한 번 되묻는다. 표현 기반이라 완벽하지 않으므로
 * 확정 판단은 클라이언트에 표시되는 실제 변경 내역(chat.reply의 changes)이 한다.
 * 사용자에게 진행 여부나 선택을 묻는 답변은 해당 없다: 되물으면 그 질문이 사용자에게 가지 않고 모델이 작업을 이어 가기 때문
 * ("추가했으면 하는데 진행할까요?" 같은 가정형도 제외).
 */
public final class ChangeClaimDetector {

    /** 가정·조건·의문형 어미 ("수정했으면", "변경됐는지", "추가했다면"): 완료 주장이 아니다. */
    private static final String NOT_DONE = "(?!으면|을|던|는지|는가|다면|더라면|더라도)";
    private static final Pattern KOREAN = Pattern.compile(
            "(수정|변경|작성|생성|추가|삭제|저장|반영|교체|적용|업데이트|덮어쓰|기록)\\s?(했|하였|해\\s?두었|해\\s?놓았|됐|되었|완료)"
                    + NOT_DONE
                    + "|(고쳤|고쳐\\s?두었|고쳐\\s?놓았|바꿨|바꾸었|만들었|지웠|옮겼|실행했|실행하였)" + NOT_DONE);
    private static final Pattern ENGLISH = Pattern.compile(
            "\\b(updated|modified|fixed|changed|created|wrote|edited|deleted|removed|applied|saved)\\b",
            Pattern.CASE_INSENSITIVE);
    /** 변경 동사에 붙은 부정(수정하지 않았·변경되지 못 등), "못 했", 차단·거절 언급. */
    private static final Pattern NEGATED = Pattern.compile(
            "(수정|변경|작성|생성|추가|삭제|저장|반영|교체|적용|실행|업데이트)\\s?(하지|되지)\\s?(않았|못)"
                    + "|못\\s?(했|하였)|할\\s?수\\s?없었|차단되|거절되");

    /**
     * 사용자에게 진행 여부·선택을 묻는 표현 ("진행할까요?", "되돌릴까요", "하시겠어요", "어느 쪽으로", "Should I").
     * "궁금한 점이 있으면 알려 주세요" 같은 맺음말은 해당 없음 (거짓 완료 보고에 자주 붙으므로).
     */
    private static final Pattern ASKS_USER = Pattern.compile(
            "[가-힣]까요|하시겠|하실래요|원하시|원하세요|괜찮으신가요|어느\\s?쪽|어떤\\s?(것|걸)으?로|어떻게\\s?할지"
                    + "|\\b(should|shall)\\s+i\\b|\\bdo\\s+you\\s+want\\b|\\bwould\\s+you\\s+like\\b",
            Pattern.CASE_INSENSITIVE);

    /** 되물을 때 모델에게 보내는 메시지 (대화 기록에는 저장하지 않음). */
    public static final String NUDGE = "[자동 확인] 방금 답변에 파일이나 시스템을 변경했다는 내용이 있지만, "
            + "이번 요청에서 변경 도구(file_edit, file_write, shell_exec 등)는 실행되지 않았습니다. "
            + "방금 답변과 이 확인 메시지는 사용자에게 전달되지 않았으니 언급하거나 사과하지 마세요. "
            + "사용자가 요청한 변경을 아직 하지 않았다면 지금 도구를 호출하고, 그렇지 않다면 실제 결과만 다시 답하세요. "
            + "사용자에게 확인이나 선택을 받아야 하는 상황이면 도구를 호출하지 말고 질문으로 답하세요.";

    private ChangeClaimDetector() {
    }

    /**
     * 완료형 변경 표현이 있고, 같은 답에 "못 했다·하지 않았다" 같은 부정 표현이 없고, 사용자에게 진행 여부·선택을 묻지 않으면 true.
     */
    public static boolean claimsChange(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        boolean claims = KOREAN.matcher(text).find() || ENGLISH.matcher(text).find();
        return claims && !NEGATED.matcher(text).find() && !asksUser(text);
    }

    /** 사용자에게 진행 여부나 선택을 묻는 답변인지. */
    public static boolean asksUser(String text) {
        return text != null && ASKS_USER.matcher(text).find();
    }
}
