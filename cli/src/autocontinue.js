/** 진척(파일 쓰기·수정, 셸 명령) 없이 연속으로 자동 이어 가는 최대 횟수. 넘으면 지금처럼 사용자 입력을 기다린다 */
export const MAX_AUTO_CONTINUE = 5;

/** 입력 하나에 자동으로 이어 가는 최대 횟수 (진척이 있어도). 같은 일을 끝없이 되풀이하지 않게 */
export const MAX_AUTO_CONTINUE_TOTAL = 20;

/** 답이 사용자에게 진행 여부·선택을 묻고 끝나서 이어 가는 경우 */
export const QUESTION = 'QUESTION';

/** 자동으로 이어 가는 오류 코드 → 끊긴 이유 */
const LIMIT_REASONS = {
  REQUEST_TIMEOUT: '요청 처리 시간 제한으로',
  LOOP_LIMIT: '도구 사용 단계 한도로',
};

/**
 * 사용자에게 진행 여부·선택을 묻는 표현 ("진행할까요?", "하시겠어요", "원하시면", "어느 쪽", "Should I").
 * 서버 ChangeClaimDetector의 ASKS_USER와 같은 목록. "궁금한 점이 있으면 말씀해 주세요" 같은 맺음말은 해당 없다.
 */
const ASKS_USER = /[가-힣]까요|하시겠|하실래요|원하시|원하세요|괜찮으신가요|어느\s?쪽|어떤\s?(것|걸)으?로|어떻게\s?할지|\b(should|shall)\s+i\b|\bdo\s+you\s+want\b|\bwould\s+you\s+like\b/i;

/** 묻는 말을 찾을 범위: 코드 블록을 뺀 마지막 몇 문장. 서버가 다시 묻지 않고 끝내는 범위(두 문장)보다 넓게 본다 */
const TAIL_SENTENCES = 3;

/** 답이 사용자에게 진행 여부나 선택을 묻고 끝났는지 (코드 블록을 뺀 마지막 세 문장) */
export function asksUser(text) {
  const prose = String(text ?? '').replace(/```[\s\S]*?(```|$)/g, '\n');
  const sentences = prose.split(/\n+|(?<=[.!?])\s+/).filter((s) => s.trim());
  return ASKS_USER.test(sentences.slice(-TAIL_SENTENCES).join(' '));
}

/** 이 결과에서 이어 갈 이유 (오류 코드 또는 QUESTION). 이어 가지 않으면 null */
function continueReason(result) {
  if (result.type === 'error' && Object.hasOwn(LIMIT_REASONS, result.code)) return result.code;
  if (result.type === 'reply' && asksUser(result.text)) return QUESTION;
  return null;
}

/** 자동으로 보내는 이어하기 요청. 대화에 사용자 메시지로 남는다 */
export function continueText(reason) {
  if (reason === QUESTION) {
    return '[pa 자동 이어하기] auto 모드라 확인을 기다리지 않습니다. 방금 물은 것은 요청과 지금까지의 맥락에 맞게 직접 정해서 '
      + '남은 작업을 이어서 진행하세요. 되돌리기 어려운 작업(파일·데이터 삭제, 배포 등)이 필요하면 실행하지 말고 그 이유를 보고하고 끝내세요.';
  }
  return `[pa 자동 이어하기] ${LIMIT_REASONS[reason]} 작업이 중간에 끊겼습니다. 지금까지 한 일을 바탕으로 남은 작업을 이어서 진행하세요.`;
}

/**
 * auto 모드에서 요청이 아래처럼 끝나면 이어하기 요청을 자동으로 보낸다.
 * - 요청 시간 제한(REQUEST_TIMEOUT)이나 단계 한도(LOOP_LIMIT)로 끊김
 * - 답이 사용자에게 진행 여부·선택을 묻고 끝남. 이어 가라고 한 바로 뒤에 진척 없이 또 물으면 사용자 답이 필요한 것으로 보고 멈춘다
 * 진척 없이 연속 MAX_AUTO_CONTINUE번이거나 모두 MAX_AUTO_CONTINUE_TOTAL번이면 멈추고,
 * ask 모드로 바뀌었거나 다른 결과(묻지 않는 답·취소·다른 오류)가 오면 멈춘다.
 * send(text) → 결과, changed() → 방금 끝난 요청에서 진척이 있었는지, showReply(result) → 이어 가기 전에 묻는 답을 보여 줌.
 * 결과: 마지막 결과 (아직 보여 주지 않은 결과).
 */
export async function autoContinue(result, { send, isAuto, ui, changed = () => false, showReply = async () => {} }) {
  let idle = 0;           // 진척 없이 연속으로 이어 간 횟수
  let askedLast = false;  // 직전 이어하기가 묻는 답에 대한 것이었는지
  for (let n = 1; isAuto(); n++) {
    const reason = continueReason(result);
    if (reason === null) break;
    const progressed = changed();
    // 이어 가라고 했는데도 진척 없이 또 물으면 사용자 답이 필요하다
    if (reason === QUESTION && askedLast && !progressed) break;
    idle = progressed ? 0 : idle + 1;
    if (idle > MAX_AUTO_CONTINUE) {
      ui.note(`진척 없이 ${MAX_AUTO_CONTINUE}번 이어 가 자동 이어하기를 멈춥니다. 계속하려면 입력하세요`);
      break;
    }
    if (n > MAX_AUTO_CONTINUE_TOTAL) {
      ui.note(`${MAX_AUTO_CONTINUE_TOTAL}번 이어 가 자동 이어하기를 멈춥니다. 계속하려면 입력하세요`);
      break;
    }
    if (reason === QUESTION) await showReply(result);
    else ui.error(`[${result.code}] ${result.message}`);
    ui.note(`↻ auto 모드라 이어서 진행합니다 (${n}/${MAX_AUTO_CONTINUE_TOTAL}, 멈추려면 Ctrl+C)`);
    askedLast = reason === QUESTION;
    result = await send(continueText(reason));
  }
  return result;
}
