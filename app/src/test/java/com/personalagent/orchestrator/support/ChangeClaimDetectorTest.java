package com.personalagent.orchestrator.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 완료형 변경 표현 판별. */
class ChangeClaimDetectorTest {

    @Test
    void 완료형_변경_표현은_true() {
        assertThat(ChangeClaimDetector.claimsChange("분모를 income으로 수정했습니다.")).isTrue();
        assertThat(ChangeClaimDetector.claimsChange("README에 한 줄 추가했습니다")).isTrue();
        assertThat(ChangeClaimDetector.claimsChange("새 파일을 생성하였습니다")).isTrue();
        assertThat(ChangeClaimDetector.claimsChange("버그를 고쳤습니다")).isTrue();
        assertThat(ChangeClaimDetector.claimsChange("설정이 변경되었습니다")).isTrue();
        assertThat(ChangeClaimDetector.claimsChange("I fixed the bug in calc.py")).isTrue();
        // 관련 없는 부정 표현이 함께 있어도 변경 완료 주장이면 true
        assertThat(ChangeClaimDetector.claimsChange("버그를 수정했습니다. 다른 문제는 발견되지 않았습니다.")).isTrue();
    }

    @Test
    void 되묻는_메시지는_직전_답이_사용자에게_전달되지_않았음을_알림() {
        assertThat(ChangeClaimDetector.NUDGE).contains("사용자에게 전달되지 않았으니 언급하거나 사과하지 마세요");
        // 확인이 필요한 상황이면 작업을 진행하지 말고 질문하라고 알림
        assertThat(ChangeClaimDetector.NUDGE).contains("도구를 호출하지 말고 질문으로 답하세요");
    }

    @Test
    void 사용자에게_진행_여부나_선택을_묻는_답은_false() {
        assertThat(ChangeClaimDetector.claimsChange("README에 설치 방법을 추가했으면 하는데, 진행할까요?")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange("어떤 부분을 수정했으면 좋겠는지 알려주세요.")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange(
                "테스트가 실패했습니다. 원인은 config.yml이 변경되었기 때문으로 보입니다. 되돌릴까요?")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange("로그를 보니 어제 누군가 이 파일을 삭제했네요. 복구할까요?")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange("설정을 변경했다면 서버를 다시 시작해야 합니다")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange("파일이 이미 수정됐는지 먼저 확인하겠습니다")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange("I updated nothing yet. Should I apply the fix?")).isFalse();
    }

    @Test
    void 맺음말이_붙은_거짓_완료_보고는_여전히_true() {
        assertThat(ChangeClaimDetector.claimsChange("수정했습니다. 궁금한 점이 있으면 알려 주세요.")).isTrue();
        assertThat(ChangeClaimDetector.claimsChange("변경했습니다. 확인해 주세요.")).isTrue();
    }

    @Test
    void 예정_제안_부정_표현은_false() {
        assertThat(ChangeClaimDetector.claimsChange("수정하겠습니다")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange("분모를 income으로 수정해야 합니다")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange("도구가 차단되어 수정하지 못했습니다")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange("승인이 없어 파일을 수정하지 않았습니다")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange("파일 목록을 확인했습니다")).isFalse();
        assertThat(ChangeClaimDetector.claimsChange(null)).isFalse();
    }
}
