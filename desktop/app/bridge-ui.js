import { formatDuration, sanitize, summarizeArgs, summarizeResult } from './cli/ui.js';

/** 도구 줄을 펼쳤을 때 보여 줄 인자·결과의 최대 길이. */
export const DETAIL_CHARS = 4000;

const cut = (text, max = DETAIL_CHARS) => (text.length <= max ? text : `${text.slice(0, max)}\n… (${text.length - max}자 더 있음)`);

/**
 * Session·Approver가 부르는 ui 메서드 → 렌더러 화면 이벤트 (docs/design/desktop-app-design.md 2.4).
 * pa의 TerminalUi와 같은 메서드를 가지며, 화면에 쓰는 대신 emit({type, …})으로 보낸다. Electron을 쓰지 않아 node --test로 시험한다.
 * ask()는 승인 카드를 띄우고 answer(id, 답)이 올 때까지 기다린다. 시간이 지나거나 signal이 끊기면 null.
 */
export class BridgeUi {
  #pending = new Map();
  #seq = 0;

  /**
   * @param emit       화면 이벤트를 렌더러로 보냄
   * @param onApproval 승인 카드를 띄울 때 (창이 앞에 없으면 작업 표시줄 깜박임)
   */
  constructor({ emit, onApproval = () => {} }) {
    this.emit = emit;
    this.onApproval = onApproval;
  }

  status(state, detail) {
    this.emit({ type: 'status', state: String(state ?? ''), detail: detail ? sanitize(detail) : '' });
  }

  /** 만들어지고 있는 답의 새 조각 (chat.delta). id가 바뀌면 새 말풍선. */
  draft(id, text) {
    this.emit({ type: 'draft', id: String(id ?? ''), text: sanitize(text) });
  }

  /** 서버에서 실행되는 도구 (ssh_exec 등). */
  activity(name, argsJson) {
    let args = {};
    try {
      args = JSON.parse(argsJson);
    } catch {
      // 표시만 하므로 무시
    }
    this.emit({ type: 'tool', phase: 'server', name, summary: sanitize(summarizeArgs(name, args)),
      detail: cut(sanitize(JSON.stringify(args, null, 2))) });
  }

  toolStart(name, args) {
    this.emit({ type: 'tool', phase: 'start', name, summary: sanitize(summarizeArgs(name, args)),
      detail: cut(sanitize(JSON.stringify(args, null, 2))) });
  }

  toolDone(name, args, result) {
    const text = typeof result === 'string' ? result : JSON.stringify(result);
    this.emit({ type: 'tool', phase: 'done', name, summary: sanitize(summarizeResult(name, text)), detail: cut(sanitize(text)) });
  }

  toolFailed(name, err) {
    this.emit({ type: 'tool', phase: 'failed', name, summary: `${err?.code ?? 'FAILED'} ${sanitize(err?.message ?? err)}` });
  }

  /** 승인 카드의 본문 (diff·명령·경고). 자동 허가·항상 허용이면 승인 요청 없이 이 미리보기만 온다. */
  preview(lines) {
    this.emit({ type: 'preview', lines: lines.map((l) => sanitize(l)) });
  }

  /**
   * 승인 카드. Approver가 만든 질문에 [w]가 있으면 "이 폴더에서 항상 승인"도 보여 준다 (셸 명령이고 항상 허용 목록이 있을 때).
   * 결과: 'y'·'n'·'w'·'a', 시간이 지나거나 중단되면 null
   */
  ask(question, timeoutMs, signal) {
    const id = `a${++this.#seq}`;
    return new Promise((resolve) => {
      if (signal?.aborted) {
        resolve(null);
        return;
      }
      const finish = (value, result) => {
        if (!this.#pending.has(id)) return;
        this.#pending.delete(id);
        clearTimeout(timer);
        signal?.removeEventListener('abort', onAbort);
        this.emit({ type: 'approval-done', id, result });
        resolve(value);
      };
      const onAbort = () => finish(null, 'cancelled');
      const timer = timeoutMs ? setTimeout(() => finish(null, 'timeout'), timeoutMs) : null;
      signal?.addEventListener('abort', onAbort, { once: true });
      this.#pending.set(id, finish);
      this.emit({ type: 'approval', id, canKeep: /\[w\]/.test(String(question)), timeoutMs: timeoutMs ?? null });
      this.onApproval();
    });
  }

  /** 승인 카드의 답. 기다리는 카드가 없으면(이미 끝남) false. */
  answer(id, value) {
    const finish = this.#pending.get(id);
    if (!finish || !['y', 'n', 'w', 'a'].includes(value)) return false;
    finish(value, value);
    return true;
  }

  /** 떠 있는 승인 카드를 모두 닫는다 (창을 닫을 때). */
  cancelAll() {
    for (const finish of [...this.#pending.values()]) finish(null, 'cancelled');
  }

  get asking() {
    return this.#pending.size > 0;
  }

  modeChanged(mode) {
    this.emit({ type: 'mode', mode });
  }

  note(text) {
    this.emit({ type: 'note', kind: 'note', text: sanitize(text) });
  }

  print(text) {
    this.emit({ type: 'note', kind: 'print', text: sanitize(text) });
  }

  /** 요청 없이 온 알림 (chat.notice). */
  notice(text) {
    this.emit({ type: 'note', kind: 'notice', text: sanitize(text) });
  }

  /** 백그라운드 명령이 끝남 (shell_exec의 yield_sec). */
  processExited(info) {
    const how = info.error ? info.error : `exit ${info.exit_code}`;
    const command = sanitize(info.command ?? '').split('\n')[0];
    this.emit({ type: 'note', kind: 'process', ok: !info.error && info.exit_code === 0,
      text: `⏹ 백그라운드 ${info.process_id} 끝남 · ${how} · ${formatDuration(info.elapsed_sec)} · `
        + `${command.length > 80 ? `${command.slice(0, 80)}…` : command}` });
  }

  /** 작업 호스트의 작업 시작·끝 (앱의 1단계에는 작업 호스트가 없어 오지 않음). */
  hostTask(msg) {
    this.emit({ type: 'note', kind: 'host', text: sanitize(`${msg.event ?? ''} ${msg.chat_id ?? ''}`.trim()) });
  }

  error(text) {
    this.emit({ type: 'error', text: sanitize(text) });
  }

  /** Session의 재연결(3초 간격 5회)이 모두 실패함. 화면 위쪽 띠의 [다시 연결]로 이어 간다. */
  disconnected() {
    this.emit({ type: 'connection', connected: false });
  }
}
