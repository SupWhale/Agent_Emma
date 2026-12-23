import { planEdit, planWrite, whitespaceWarning } from './tools/files.js';
import { syntaxWarning } from './tools/check.js';

export const MODES = ['ask', 'auto'];
const PREVIEW_LINES = 40;

function limitLines(lines, max = PREVIEW_LINES) {
  if (lines.length <= max) return lines;
  return [...lines.slice(0, max), `… (${lines.length - max}줄 더 있음)`];
}

const warningLines = (...warnings) => warnings.filter(Boolean).map((w) => `⚠ ${w}`);

/**
 * 승인 미리보기 줄 목록. file_edit는 일치 검사를, file_write는 덮어쓰기 전 읽기 확인을 먼저 해서 실패하면 ToolError를 던진다
 * (승인을 묻기 전에 EDIT_MATCH_ERROR·NOT_READ를 돌려주기 위함).
 */
export function buildPreview(name, args, runner) {
  switch (name) {
    case 'file_edit': {
      const plan = planEdit(runner.paths, args);
      if (plan.insert) {
        // 끼워 넣기: 기존 줄은 그대로이므로 넣는 줄만 (앞뒤 줄바꿈은 줄 구분이라 뺌)
        return [
          `${plan.rel}  (${plan.line}번째 줄에 넣음)`,
          ...limitLines(plan.newStr.replace(/^\n|\n$/g, '').split('\n').map((l) => `+ ${l}`)),
          ...warningLines(whitespaceWarning(plan), syntaxWarning(plan.rel, plan.updated)),
        ];
      }
      return [
        `${plan.rel}  (${plan.line}번째 줄 부근)`,
        ...limitLines(plan.oldStr.split('\n').map((l) => `- ${l}`)),
        ...limitLines(plan.newStr.split('\n').map((l) => `+ ${l}`)),
        ...warningLines(whitespaceWarning(plan), syntaxWarning(plan.rel, plan.updated)),
      ];
    }
    case 'file_write': {
      const plan = planWrite(runner.paths, args, runner.reads);
      const newLines = plan.content.split('\n');
      let head = `${plan.rel}  (새 파일, ${newLines.length}줄)`;
      if (plan.append) head = `${plan.rel}  (이어 쓰기: ${newLines.length}줄 추가)`;
      else if (plan.previous !== null) head = `${plan.rel}  (덮어쓰기: ${plan.previous.split('\n').length}줄 → ${newLines.length}줄)`;
      return [head, ...limitLines(newLines.map((l) => `+ ${l}`)), ...warningLines(syntaxWarning(plan.rel, plan.after))];
    }
    case 'shell_exec':
      return [`$ ${args.command}`, `  (작업 디렉터리: ${runner.root})`];
    default:
      return [JSON.stringify(args)];
  }
}

const ASK = '승인할까요? [y] 승인 / [n] 거절 / [a] 지금부터 자동 허가 › ';
const ASK_KEEP = '승인할까요? [y] 승인 / [n] 거절 / [w] 이 폴더에서 이 명령 항상 승인 / [a] 지금부터 자동 허가 › ';

/**
 * 위험 도구 승인. 모드는 ask(매번 물어보기) / auto(자동 허가)이며 사용자 입력으로만 바뀐다.
 * allowList가 있으면 이 폴더에서 항상 허용한 명령은 묻지 않고, 질문에 [w](항상 허용에 넣기)를 더한다.
 * ui.ask(question, timeoutMs)는 답 문자열 또는 시간 초과 시 null을 돌려준다.
 */
export class Approver {
  constructor({ mode = 'ask', interactive = true, ui, allowList = null }) {
    this.mode = mode;
    this.interactive = interactive;
    this.ui = ui;
    this.allowList = allowList;
  }

  setMode(mode) {
    if (!MODES.includes(mode) || mode === this.mode) return;
    this.mode = mode;
    this.ui.modeChanged(mode);
  }

  toggle() {
    this.setMode(this.mode === 'ask' ? 'auto' : 'ask');
  }

  /** 이 폴더에서 항상 허용한 작업인지 (allow: { tool, command }). */
  isAlwaysAllowed(allow) {
    return Boolean(allow && this.allowList?.has(allow.tool, allow.command));
  }

  /**
   * 승인 결정. preview는 화면에 보여줄 줄 목록.
   * allow: 항상 허용할 수 있는 작업 { tool, command } (shell_exec만, 아니면 null)
   * onAsk(asking): 사람에게 묻기 시작할 때 true, 답을 받거나 그만둘 때 false (서버의 제한 시간 시계를 멈추기 위함)
   * reason: always(항상 허용) / auto(자동 허가) / user(사용자 결정) / non_interactive(비대화형이라 물을 수 없음) / timeout / cancelled
   */
  async approve({ preview, timeoutMs, signal, allow = null, onAsk = null }) {
    this.ui.preview(preview);
    if (this.isAlwaysAllowed(allow)) {
      this.ui.note('(항상 허용: 이 폴더)');
      return { approved: true, reason: 'always' };
    }
    if (this.mode === 'auto') {
      this.ui.note('(자동 허가)');
      return { approved: true, reason: 'auto' };
    }
    if (!this.interactive) {
      this.ui.note('승인이 필요한 작업이라 거절했습니다 (--auto로 자동 허가 가능)');
      return { approved: false, reason: 'non_interactive' };
    }
    const canKeep = Boolean(allow && this.allowList);
    onAsk?.(true);
    try {
      for (;;) {
        const answer = await this.ui.ask(canKeep ? ASK_KEEP : ASK, timeoutMs, signal);
        if (signal?.aborted) return { approved: false, reason: 'cancelled' };
        if (answer === null) {
          this.ui.note('승인 대기 시간이 지나 거절했습니다');
          return { approved: false, reason: 'timeout' };
        }
        // 질문 중에 Shift+Tab으로 auto로 바꿨다면 승인으로 처리
        if (this.mode === 'auto') return { approved: true, reason: 'auto' };
        const a = answer.trim().toLowerCase();
        if (a === 'y' || a === 'yes') return { approved: true, reason: 'user' };
        if (a === 'n' || a === 'no') return { approved: false, reason: 'user' };
        if (a === 'w' && canKeep) {
          this.#keep(allow);
          return { approved: true, reason: 'user' };
        }
        if (a === 'a') {
          this.setMode('auto');
          return { approved: true, reason: 'user' };
        }
      }
    } finally {
      onAsk?.(false);
    }
  }

  #keep({ tool, command }) {
    try {
      const { added } = this.allowList.add(tool, command);
      this.ui.note(added ? '이 폴더의 항상 허용 목록에 넣었습니다 (pa approvals로 보기·빼기)' : '이미 항상 허용 목록에 있습니다');
    } catch (e) {
      this.ui.note(`항상 허용 목록에 저장하지 못해 이번만 승인합니다: ${e.message}`);
    }
  }
}
