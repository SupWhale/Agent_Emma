import { ToolError, invalid } from './errors.js';
import { requiredString } from './args.js';
import { MAX_YIELD_SEC, resultOf, runningJson } from './shell.js';

/** 동시에 돌릴 수 있는 백그라운드 명령 수 (docs/design/background-schedule-design.md 2.1). */
export const MAX_RUNNING = 4;
/** 끝난 백그라운드 명령을 기억하는 수. */
const KEEP_FINISHED = 20;
const DEFAULT_WAIT_SEC = 30;
const DEFAULT_TAIL_LINES = 50;
const MAX_TAIL_LINES = 200;
/** 끝 알림에 담는 출력 끝 줄 수. */
const NOTICE_TAIL_LINES = 5;

/**
 * yield_sec로 넘긴 백그라운드 명령 목록과 process 도구.
 * onExit(info): 백그라운드 명령이 끝나면 부른다 (closeAll로 끝낸 것은 부르지 않음).
 */
export class ProcessTable {
  constructor({ onExit } = {}) {
    this.items = new Map();
    this.seq = 0;
    this.onExit = onExit ?? null;
    this.closing = false;
  }

  /** 새 백그라운드 명령을 받을 수 있는지. 아니면 BUSY. */
  ensureRoom() {
    const running = [...this.items.values()].filter((p) => !p.run.outcome).length;
    if (running >= MAX_RUNNING) {
      throw new ToolError('BUSY', `백그라운드 명령은 ${MAX_RUNNING}개까지입니다. process로 끝난 것을 확인하거나 kill하세요`);
    }
  }

  /** 백그라운드로 넘긴 명령 등록. chatId: 시작한 대화 (끝 알림을 남길 곳). */
  add(run, { chatId = null } = {}) {
    const id = `p${++this.seq}`;
    run.extra.process_id = id;
    this.items.set(id, { id, run, chatId });
    run.ended.then(() => {
      this.#forgetOld();
      if (!this.closing) this.onExit?.(this.#exitInfo(this.items.get(id) ?? { id, run, chatId }));
    });
    return id;
  }

  /** process 도구. */
  async run(args, { signal } = {}) {
    const action = requiredString(args, 'action');
    if (action === 'list') return this.#list();
    const entry = this.items.get(requiredString(args, 'process_id'));
    if (!entry) throw new ToolError('NOT_FOUND', `백그라운드 명령이 없습니다: ${args.process_id} (process의 list로 확인)`);
    switch (action) {
      case 'poll': return this.#poll(entry, args, signal);
      case 'log': {
        const lines = optionalNonNegativeInt(args, 'tail_lines') ?? DEFAULT_TAIL_LINES;
        if (lines < 1 || lines > MAX_TAIL_LINES) throw invalid(`tail_lines는 1~${MAX_TAIL_LINES}이어야 합니다`);
        return JSON.stringify({ process_id: entry.id, running: !entry.run.outcome,
          output_tail: entry.run.tail(lines, 8000) });
      }
      case 'kill': {
        if (entry.run.outcome) return JSON.stringify({ process_id: entry.id, killed: false });
        entry.run.stop('kill');
        await entry.run.ended;
        return JSON.stringify({ process_id: entry.id, killed: true });
      }
      default:
        throw invalid('action은 list, poll, log, kill 중 하나입니다');
    }
  }

  /** pa를 끝낼 때: 실행 중인 백그라운드 명령을 모두 끝낸다 (알림 없음). */
  closeAll() {
    this.closing = true;
    for (const { run } of this.items.values()) run.stop('kill');
  }

  async #poll(entry, args, signal) {
    const waitSec = optionalNonNegativeInt(args, 'wait_sec') ?? DEFAULT_WAIT_SEC;
    if (waitSec > MAX_YIELD_SEC) throw invalid(`wait_sec는 0~${MAX_YIELD_SEC}이어야 합니다`);
    if (!entry.run.outcome && waitSec > 0) {
      let timer;
      let onAbort;
      await Promise.race([
        entry.run.ended,
        new Promise((resolve) => { timer = setTimeout(resolve, waitSec * 1000); }),
        new Promise((resolve) => {
          onAbort = resolve;
          signal?.addEventListener('abort', onAbort, { once: true });
        }),
      ]);
      clearTimeout(timer);
      signal?.removeEventListener('abort', onAbort);
    }
    if (signal?.aborted) throw new ToolError('CANCELLED', '기다리기를 중단했습니다 (명령은 계속 실행 중)');
    return entry.run.outcome ? resultOf(entry.run) : runningJson(entry.id, entry.run);
  }

  #list() {
    const processes = [...this.items.values()].reverse().map(({ id, run }) => ({
      process_id: id,
      command: run.command.length <= 200 ? run.command : `${run.command.slice(0, 200)}…`,
      running: !run.outcome,
      exit_code: exitCodeOf(run),
      ...(run.outcome?.error ? { error: run.outcome.error.code } : {}),
      elapsed_sec: elapsedSec(run),
    }));
    return JSON.stringify({ processes });
  }

  #exitInfo({ id, run, chatId }) {
    let outputFile = null;
    try {
      outputFile = run.outcome.result ? JSON.parse(run.outcome.result).output_file ?? null : null;
    } catch {
      // 결과 JSON이 아님
    }
    return { process_id: id, chat_id: chatId, command: run.command, exit_code: exitCodeOf(run),
      error: run.outcome.error?.code ?? null, elapsed_sec: elapsedSec(run), output_tail: run.tail(NOTICE_TAIL_LINES, 1000),
      output_file: outputFile };
  }

  /** 끝난 것은 최근 KEEP_FINISHED개만 남긴다. */
  #forgetOld() {
    const finished = [...this.items.values()].filter((p) => p.run.outcome);
    for (const p of finished.slice(0, Math.max(0, finished.length - KEEP_FINISHED))) this.items.delete(p.id);
  }
}

function exitCodeOf(run) {
  if (!run.outcome?.result) return null;
  try {
    return JSON.parse(run.outcome.result).exit_code ?? null;
  } catch {
    return null;
  }
}

function elapsedSec(run) {
  return Math.floor(((run.endedAt ?? Date.now()) - run.startedAt) / 1000);
}

/** 선택 0 이상의 정수 인자. 없으면 undefined. */
function optionalNonNegativeInt(args, name) {
  const v = args[name];
  if (v === undefined || v === null) return undefined;
  if (!Number.isInteger(v) || v < 0) throw invalid(`${name}는 0 이상의 정수여야 합니다`);
  return v;
}

