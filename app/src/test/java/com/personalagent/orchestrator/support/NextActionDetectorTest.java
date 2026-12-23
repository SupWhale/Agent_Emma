package com.personalagent.orchestrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** "다음에 할 일"만 말하고 끝난 답 판별. 예문은 실제로 멈췄던 답(chat 122·114·83)과 정상 답. */
class NextActionDetectorTest {

    @Test
    void 다음_행동을_예고하고_끝난_답은_true() {
        assertThat(NextActionDetector.announcesNextAction("먼저 `copy-cli.mjs`의 내용을 확인하겠습니다.")).isTrue();
        assertThat(NextActionDetector.announcesNextAction(
                "`desktop/app/main.js`를 수정하여 `Controller`를 연결했습니다.\n\n현재 `main.js`의 내용을 확인하겠습니다.")).isTrue();
        assertThat(NextActionDetector.announcesNextAction(
                "어떤 화면들이 있는지 확인해 보겠습니다.")).isTrue();
        assertThat(NextActionDetector.announcesNextAction(
                "게임 클라이언트가 어디에 있는지 `apps` 디렉터리를 먼저 확인해 볼게요.")).isTrue();
        assertThat(NextActionDetector.announcesNextAction("확인할게요")).isTrue();
        assertThat(NextActionDetector.announcesNextAction("**먼저 `package.json`을 수정하겠습니다.**")).isTrue();
        assertThat(NextActionDetector.announcesNextAction("진행해 볼게요! 🚀")).isTrue();
        assertThat(NextActionDetector.announcesNextAction("Let me check the file first.")).isTrue();
        assertThat(NextActionDetector.announcesNextAction("Next, I’ll run the tests.")).isTrue();
        assertThat(NextActionDetector.announcesNextAction("네, 그렇게 진행하겠습니다.")).isTrue();   // 동의가 아니라 예고
    }

    @Test
    void 예고_뒤에_괄호_설명이_한_문장_붙어도_true() {
        assertThat(NextActionDetector.announcesNextAction(
                "`Game.tsx` 파일의 뒷부분을 더 읽어볼게요. (현재는 앞부분만 읽었습니다.)")).isTrue();
        assertThat(NextActionDetector.announcesNextAction(
                "이 작업을 진행하겠습니다. (실제로는 `file_edit`을 사용합니다.)")).isTrue();
    }

    @Test
    void 코드_블록은_빼고_그_앞뒤_문장으로_판단() {
        assertThat(NextActionDetector.announcesNextAction(
                "### 2. `desktop/app/main.js` 작성 (1/2)\n\n```javascript\nconst a = 1;\n```\n\n이어서 작성하겠습니다.")).isTrue();
        assertThat(NextActionDetector.announcesNextAction(
                "다음과 같이 수정하겠습니다:\n```js\nexport class BridgeUi {}\n```")).isTrue();
        // 코드 안의 문장은 보지 않는다
        assertThat(NextActionDetector.announcesNextAction(
                "수정을 마쳤습니다.\n```js\n// 이제 저장하겠습니다.\n```")).isFalse();
    }

    @Test
    void 작업을_마친_답은_false() {
        assertThat(NextActionDetector.announcesNextAction("현재 대화는 **122번** 대화입니다. (채팅 ID: 122)")).isFalse();
        assertThat(NextActionDetector.announcesNextAction(
                "앱 화면이 정상적으로 나타나는지 확인해 주세요. 만약 화면에 아무것도 안 나오거나 에러가 있다면 말씀해 주세요!")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("모든 파일을 작성했습니다. 이제 실행하면 되겠습니다.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("테스트 12개가 모두 통과했습니다.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("Done. Let me know if you need anything else.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction(null)).isFalse();
        assertThat(NextActionDetector.announcesNextAction(" ")).isFalse();
    }

    @Test
    void 사용자에게_묻는_답은_false() {
        assertThat(NextActionDetector.announcesNextAction(
                "다음 단계로 진행할까요? (예: 프론트엔드 UI 구현 시작)")).isFalse();
        assertThat(NextActionDetector.announcesNextAction(
                "먼저 게임이 어디에 설치되어 있는지 찾아볼까요? (D: 드라이브 위주로 검색하겠습니다.)")).isFalse();
    }

    @Test
    void 행동이_아닌_겠과_조건부_제안_앞으로의_약속은_false() {
        assertThat(NextActionDetector.announcesNextAction("이 방법이 더 안정적이라 좋겠습니다.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("원인은 아직 모르겠습니다.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("이제 같은 오류는 다시 나지 않겠습니다.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("원하시면 테스트도 추가하겠습니다.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("문제가 있으면 다시 수정하겠습니다.")).isFalse();
        // 지시나 기억하라는 말에 대한 동의·다짐
        assertThat(NextActionDetector.announcesNextAction("네, 그렇게 하겠습니다.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("기억하겠습니다.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("I'll keep that in mind.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("앞으로 큰 파일은 나눠 쓰겠습니다.")).isFalse();
        assertThat(NextActionDetector.announcesNextAction("I'll be here if you need more help.")).isFalse();
    }

    @Test
    void 마지막_두_문장만_본다() {
        assertThat(NextActionDetector.announcesNextAction(
                "먼저 파일을 확인하겠습니다. 확인 결과 문제가 없었습니다. 모든 작업을 마쳤습니다.")).isFalse();
        assertThat(NextActionDetector.lastSentences("하나. 둘! 셋?\n\n넷"))
                .containsExactly("셋", "넷");
    }
}
