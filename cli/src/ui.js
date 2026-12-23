import readline from 'node:readline';
import { InputFilter } from './input.js';

const SPINNER = ['⠋', '⠙', '⠹', '⠸', '⠼', '⠴', '⠦', '⠧', '⠇', '⠏'];
const STATUS_TEXT = {
  THINKING: '생각 중',
  TOOL_RUNNING: '도구 실행 중',
  WORKER_RUNNING: '하위 에이전트 실행 중',
  WAITING_APPROVAL: '승인 대기 중',
};

/** 서버·도구 출력의 제어 문자 제거 (줄바꿈·탭 제외). 터미널 이스케이프 주입 방지. */
export function sanitize(text) {
  return String(text ?? '').replace(/[\x00-\x08\x0b-\x1f\x7f-\x9f]/g, '');
}

/** 색상 사용 여부: TTY이고 NO_COLOR가 없을 때. */
export function useColor(stream = process.stdout, env = process.env) {
  return !!stream.isTTY && !('NO_COLOR' in env);
}

/** 도구 인자 한 줄 요약. */
export function summarizeArgs(name, args) {
  switch (name) {
    case 'shell_exec': return args.command ?? '';
    case 'file_search': return [`"${args.pattern ?? ''}"`, args.glob, args.path].filter(Boolean).join('  ');
    case 'process': return [args.action, args.process_id].filter(Boolean).join(' ');
    default: return args.path ?? args.host ?? '';
  }
}

/** 도구 결과 한 줄 요약. */
export function summarizeResult(name, result) {
  const syntax = (r) => (r.syntax_error ? ' · 구문 오류' : '');
  try {
    switch (name) {
      case 'file_read': {
        // 일부만 읽었으면 끝의 안내 줄: [전체 N줄 중 a~b줄입니다…]
        const m = /\[(전체 \d+줄(?: 이상)?) 중 (\d+)~(\d+)줄/.exec(result.slice(result.lastIndexOf('\n') + 1));
        return m ? `${m[2]}~${m[3]}줄 (${m[1]})` : `${result.split('\n').length}줄`;
      }
      case 'file_list': return `${JSON.parse(result).length}개 항목`;
      case 'file_search': {
        const r = JSON.parse(result);
        return `${r.matches.length}건${r.truncated ? ' 이상' : ''}`;
      }
      case 'file_write': {
        const r = JSON.parse(result);
        return `${r.written_bytes} bytes${syntax(r)}`;
      }
      case 'file_edit': {
        const r = JSON.parse(result);
        return `수정됨${r.line ? ` (${r.line}번째 줄)` : ''}${r.matched === 'whitespace' ? ' · 공백 무시' : ''}${syntax(r)}`;
      }
      case 'shell_exec':
      case 'process': {
        const r = JSON.parse(result);
        if (r.processes) return `백그라운드 명령 ${r.processes.length}개`;
        if (r.killed !== undefined) return r.killed ? '중단함' : '이미 끝남';
        if (r.running === true) return `백그라운드 실행 중 · ${r.process_id} · ${formatDuration(r.elapsed_sec)}`;
        if (r.exit_code === undefined) return r.running === false ? '끝남' : '완료';
        return `exit ${r.exit_code}${r.output_file ? ` · 전체 출력 ${r.output_file}` : ''}`;
      }
      default: return '완료';
    }
  } catch {
    return '완료';
  }
}

/** 걸린 시간. 예: 45초, 3분 12초 */
export function formatDuration(sec) {
  const s = Math.max(0, Math.floor(Number(sec) || 0));
  return s < 60 ? `${s}초` : `${Math.floor(s / 60)}분${s % 60 ? ` ${s % 60}초` : ''}`;
}

/** 실행되지 않았거나 실패한 도구 요약. 예: "file_edit(REJECTED) ×2, ssh_exec(TIMEOUT)" */
export function summarizeToolErrors(toolErrors) {
  const counts = new Map();
  for (const e of toolErrors) {
    const key = `${e.name}(${e.error})`;
    counts.set(key, (counts.get(key) ?? 0) + 1);
  }
  return [...counts].map(([k, n]) => (n > 1 ? `${k} ×${n}` : k)).join(', ');
}

/**
 * 답변 아래에 붙이는 사실 표시 (모델 답변과 무관하게 서버가 기록한 실제 결과).
 * 도구를 쓴 요청이면 실제로 실행된 변경을 항상 보여주고, 실행되지 않았거나 실패한 도구가 있으면 경고를 더한다.
 */
export function factLines({ toolCount = 0, changes = [], toolErrors = [] } = {}) {
  const lines = [];
  if (toolCount > 0) {
    const done = changes.map((c) => (c.target ? `${c.target}(${c.name})` : c.name)).join(', ');
    lines.push(`✎ 실제로 실행된 변경: ${done || '없음'}`);
  }
  if (toolErrors.length) {
    lines.push(`⚠ 실행되지 않았거나 실패한 작업: ${summarizeToolErrors(toolErrors)} — 답변 내용과 다르면 이 표시가 실제 결과입니다`);
  }
  return lines;
}

/** 터미널 UI: 입력(readline), 상태 스피너, 도구 줄, 승인 질문, Shift+Tab·Ctrl+C 처리. */
export class TerminalUi {
  constructor({ stdin = process.stdin, stdout = process.stdout, env = process.env } = {}) {
    this.out = stdout;
    this.color = useColor(stdout, env);
    this.tty = !!stdin.isTTY && !!stdout.isTTY;
    this.toggleHandlers = [];
    this.interruptHandlers = [];
    this.spinner = null;
    this.statusText = '';
    this.draftState = null;   // 만들어지고 있는 답변 {id, text, open}
    this.promptText = '';
    this.prompting = false;   // 입력 줄을 기다리는 중 (프롬프트 표시 상태)

    let input = stdin;
    if (this.tty) {
      // Shift+Tab은 모드 전환으로 가로채고, 붙여넣은 여러 줄은 한 줄(↵)로 묶어 Enter를 눌러야 보내지게 한다
      const filter = new InputFilter({ onShiftTab: () => this.toggleHandlers.forEach((h) => h()) });
      stdin.setRawMode?.(true);
      stdin.pipe(filter);
      filter.isTTY = true;
      filter.setRawMode = () => {};
      input = filter;
    }
    this.rl = readline.createInterface({ input, output: stdout, terminal: this.tty, historySize: 200 });
    this.rl.on('SIGINT', () => this.interruptHandlers.forEach((h) => h()));
    this.lines = [];
    this.lineWaiters = [];
    this.closed = false;
    this.rl.on('line', (line) => {
      this.prompting = false;
      const w = this.lineWaiters.shift();
      if (w) w(line);
      else if (!this.busyLineHandler?.(line)) this.lines.push(line);
    });
    this.rl.on('close', () => {
      this.closed = true;
      this.lineWaiters.splice(0).forEach((w) => w(null));
    });
  }

  onToggle(handler) {
    this.toggleHandlers.push(handler);
  }

  /** 입력을 기다리지 않을 때(작업 중) 들어온 줄을 먼저 넘긴다. handler가 true를 돌려주면 다음 입력으로 쌓지 않는다. */
  onBusyLine(handler) {
    this.busyLineHandler = handler;
  }

  onInterrupt(handler) {
    this.interruptHandlers.push(handler);
  }

  #paint(code, text) {
    return this.color ? `\x1b[${code}m${text}\x1b[0m` : text;
  }

  #write(text) {
    this.#endDraftLine();
    if (this.prompting && this.tty) {
      // 입력 중인 줄 위에 출력하고 프롬프트와 입력 내용을 다시 그린다
      this.out.write('\r\x1b[2K');
      this.out.write(text);
      this.rl.prompt(true);
      return;
    }
    this.#clearSpinnerLine();
    this.out.write(text);
    this.#drawSpinner();
  }

  /** 쓰고 있던 임시 답변 줄을 끝낸다 (다른 출력 전에). 내용은 최종 답변과 비교하려고 남긴다. */
  #endDraftLine() {
    const d = this.draftState;
    if (!d?.open) return;
    if (d.text && !d.text.endsWith('\n')) this.out.write('\n');
    d.open = false;
  }

  /** 프롬프트 문자열 변경 (승인 모드 표시). 입력 대기 중이면 바로 다시 그린다. */
  setPromptText(text) {
    this.promptText = text;
    this.rl.setPrompt(text);
    if (this.prompting && this.tty) {
      this.out.write('\r\x1b[2K');
      this.rl.prompt(true);
    }
  }

  #clearSpinnerLine() {
    if (this.spinner && this.tty) this.out.write('\r\x1b[2K');
  }

  #drawSpinner() {
    if (this.spinner && this.tty) {
      this.out.write(this.#paint('2', `${SPINNER[this.spinner.frame % SPINNER.length]} ${this.statusText}…`));
    }
  }

  /** 입력 한 줄. 입력이 끝나면(EOF) null. */
  prompt(promptText) {
    this.stopStatus();
    this.draftState = null;
    if (this.lines.length) return Promise.resolve(this.lines.shift());
    if (this.closed) return Promise.resolve(null);
    this.promptText = promptText;
    this.prompting = true;
    this.rl.setPrompt(promptText);
    this.rl.prompt();
    return new Promise((resolve) => this.lineWaiters.push(resolve));
  }

  /** 진행 중 질문. 시간 초과·취소 시 null. */
  ask(question, timeoutMs, signal) {
    this.stopStatus();
    if (this.closed) return Promise.resolve(null);
    // 처리 중에 입력해 둔 글자가 답으로 섞이지 않게 현재 줄을 비운다 (입력 프롬프트가 다시 그려지지 않게 먼저 비움)
    this.rl.setPrompt('');
    this.rl.write(null, { ctrl: true, name: 'u' });
    const signals = [signal, timeoutMs ? AbortSignal.timeout(timeoutMs) : null].filter(Boolean);
    const combined = signals.length ? AbortSignal.any(signals) : undefined;
    return new Promise((resolve) => {
      if (combined?.aborted) {
        resolve(null);
        return;
      }
      const onAbort = () => {
        this.out.write('\n');
        resolve(null);
      };
      combined?.addEventListener('abort', onAbort, { once: true });
      this.rl.question(this.#paint('33', `  ${question}`), { signal: combined }, (answer) => {
        combined?.removeEventListener('abort', onAbort);
        resolve(answer);
      });
    });
  }

  header({ workspace, chatId, mode }) {
    // print는 ESC까지 지우므로, 받은 값만 지우고 칠한 줄은 그대로 쓴다
    this.#write(`${this.#paint('1', `personal-agent · ${sanitize(workspace)} · chat ${sanitize(chatId)}`)}  ${this.#modeLabel(mode)}\n`);
    this.#write(`${this.#paint('2', 'Enter 전송 · Shift+Tab 승인 모드 전환 · Ctrl+C 취소 · /help')}\n`);
  }

  #modeLabel(mode) {
    return mode === 'auto'
      ? this.#paint('31', '승인: 자동 허가')
      : this.#paint('32', '승인: 매번 물어보기');
  }

  modeChanged(mode) {
    this.#write(`${this.#modeLabel(mode)}${mode === 'auto' ? this.#paint('31', '  — 위험 도구를 묻지 않고 실행합니다') : ''}\n`);
  }

  status(state, detail) {
    const label = STATUS_TEXT[state] ?? state;
    this.statusText = detail ? `${label}: ${sanitize(detail)}` : label;
    // 답변을 쓰는 중에는 스피너를 그리지 않는다 (같은 줄을 덮어쓰므로)
    if (!this.tty || this.draftState?.open) return;
    if (!this.spinner) {
      this.spinner = { frame: 0, timer: setInterval(() => {
        this.spinner.frame++;
        this.#clearSpinnerLine();
        this.#drawSpinner();
      }, 100) };
      this.spinner.timer.unref?.();
    }
    this.#clearSpinnerLine();
    this.#drawSpinner();
  }

  stopStatus() {
    if (!this.spinner) return;
    clearInterval(this.spinner.timer);
    this.#clearSpinnerLine();
    this.spinner = null;
  }

  toolStart(name, args) {
    this.#write(`${this.#paint('36', '●')} ${this.#paint('1', name.padEnd(12))} ${sanitize(summarizeArgs(name, args))}\n`);
  }

  toolDone(name, args, result) {
    this.#write(this.#paint('2', `  → ${summarizeResult(name, result)}\n`));
  }

  toolFailed(name, err) {
    this.#write(this.#paint('31', `  ✗ ${err.code} ${sanitize(err.message)}\n`));
  }

  activity(name, argsJson) {
    let args = {};
    try {
      args = JSON.parse(argsJson);
    } catch {
      // 표시만 하므로 무시
    }
    this.#write(`${this.#paint('35', '●')} ${this.#paint('1', name.padEnd(12))} ${sanitize(summarizeArgs(name, args))} ${this.#paint('2', '(서버)')}\n`);
  }

  preview(lines) {
    const body = lines.map((l) => {
      const t = sanitize(l);
      if (t.startsWith('+ ')) return this.#paint('32', `  │ ${t}`);
      if (t.startsWith('- ')) return this.#paint('31', `  │ ${t}`);
      if (t.startsWith('⚠ ')) return this.#paint('33', `  │ ${t}`);
      return `  │ ${t}`;
    });
    this.#write(`${body.join('\n')}\n`);
  }

  note(text) {
    this.#write(this.#paint('2', `  ${sanitize(text)}\n`));
  }

  print(text) {
    this.#write(`${sanitize(text)}\n`);
  }

  /** 만들어지고 있는 답변 조각 (chat.delta). draft_id가 바뀌면 새 줄에서 다시 시작한다. */
  draft(id, text) {
    if (!this.tty) return;
    const t = sanitize(text);
    if (this.draftState?.id !== id) {
      this.#endDraftLine();
      this.draftState = { id, text: '', open: false };
    }
    if (!this.draftState.open) {
      this.stopStatus();
      this.draftState.open = true;
    }
    this.out.write(t);
    this.draftState.text += t;
  }

  reply(text, facts = {}) {
    this.stopStatus();
    const drafted = this.draftState?.text;
    this.#endDraftLine();
    this.draftState = null;
    // 실시간으로 이미 보여 준 답변과 같으면 다시 쓰지 않는다
    if (drafted === undefined || drafted.trim() !== sanitize(text).trim()) {
      this.out.write(`${sanitize(text)}\n`);
    }
    for (const line of factLines(facts)) {
      // 모델 답변과 무관하게 서버가 알려준 실제 결과. 답변이 이와 다르면 답변이 틀린 것
      this.out.write(this.#paint(line.startsWith('⚠') ? '33' : '2', `${sanitize(line)}\n`));
    }
    this.out.write('\n');
  }

  error(text) {
    this.#write(this.#paint('31', `${sanitize(text)}\n`));
  }

  /** 요청 없이 온 알림 (chat.notice). */
  notice(text) {
    this.#write(`${sanitize(text)}\n`);
  }

  /** pa host 시작 화면. */
  hostBanner({ name, root, approval, tools }) {
    const how = approval === 'local'
      ? this.#paint('32', '승인: 이 터미널에서 직접 승인')
      : this.#paint('33', '승인: 작업을 맡긴 에이전트가 승인한 위험 작업만 실행');
    this.#write(`${this.#paint('1', `엠마 작업 호스트 · ${sanitize(name)} · ${sanitize(root)}`)}\n`);
    this.#write(`${how}\n`);
    this.print(`도구: ${tools.join(', ')}`);
    this.#write(this.#paint('2', `다른 에이전트가 run_task의 client에 "${sanitize(name)}"를 넣으면 이 폴더에서 작업합니다. 종료: Ctrl+C\n\n`));
  }

  /** 백그라운드 명령이 끝남 (shell_exec의 yield_sec). */
  processExited(info) {
    const how = info.error ? info.error : `exit ${info.exit_code}`;
    const ok = !info.error && info.exit_code === 0;
    const command = sanitize(info.command ?? '').split('\n')[0];
    this.#write(`${this.#paint(ok ? '32' : '31', '⏹')} 백그라운드 ${info.process_id} 끝남 · ${how} · `
      + `${formatDuration(info.elapsed_sec)} · ${command.length > 80 ? `${command.slice(0, 80)}…` : command}\n`);
  }

  /** host.task: 이 호스트에서 실행하는 MCP 작업의 시작·끝. */
  hostTask(msg) {
    this.stopStatus();
    if (msg.event === 'started') {
      const first = sanitize(msg.instruction ?? '').split('\n')[0];
      const head = first.length > 80 ? `${first.slice(0, 80)}…` : first;
      this.#write(`${this.#paint('36', '▶')} ${this.#paint('1', `작업 시작 (chat ${msg.chat_id})`)}: ${head}\n`);
    } else if (msg.event === 'finished') {
      const code = msg.error_code ? ` (${sanitize(msg.error_code)})` : '';
      const color = msg.status === 'completed' ? '32' : '31';
      this.#write(`${this.#paint(color, '■')} 작업 끝: ${sanitize(msg.status)}${code}\n\n`);
    }
  }

  disconnected() {
    this.error('서버에 다시 연결하지 못했습니다. 종료 후 다시 실행하세요.');
  }

  close() {
    this.stopStatus();
    this.rl.close();
    if (this.tty) process.stdin.setRawMode?.(false);
  }
}
