import { killTree, spawnShell } from '../platform.js';
import { ToolError, invalid } from './errors.js';
import { optionalPositiveInt, requiredString } from './args.js';
import { OutputBuffer, shellResultJson, wasCut } from './limit.js';
import { OutputSpill } from './outputs.js';

/** 자식 프로세스에 넘기지 않을 환경 변수. */
const HIDDEN_ENV = ['PA_TOKEN'];

/** yield_sec 최대 (docs/design/background-schedule-design.md 2.1). */
export const MAX_YIELD_SEC = 120;

/** 끝 줄을 보여 주려고 보관하는 최근 출력(stdout·stderr를 받은 순서대로) 길이. */
const RECENT_CHARS = 16000;

/**
 * 셸 명령 1건 실행. 결과는 ended(항상 resolve)로 기다리고, outcome에 {result} 또는 {error: ToolError}가 남는다.
 * stop(reason): 'timeout'·'cancel'·'kill'이면 프로세스 트리를 종료한다.
 * extra: 결과 JSON에 붙일 값 (백그라운드면 process_id). 끝나기 전에 정하면 반영된다.
 */
export function startShell(ctx, command, limitMs) {
  const env = { ...process.env };
  for (const k of HIDDEN_ENV) delete env[k];
  let child;
  try {
    child = spawnShell(ctx.shell, command, { cwd: ctx.root, env });
  } catch (e) {
    throw new ToolError('FAILED', `셸 실행 실패: ${e.message}`);
  }
  // 두 출력 모두 결과 한도 전체까지 앞·뒤를 보관하고, 결과를 만들 때 한도 안에서 나눈다(JSON이 잘리지 않게)
  const out = new OutputBuffer(ctx.maxOutputChars);
  const err = new OutputBuffer(ctx.maxOutputChars);
  const spill = new OutputSpill(ctx.root);
  const run = {
    command,
    startedAt: Date.now(),
    endedAt: null,
    outcome: null,
    extra: {},
    recent: '',
    stop,
    /** 최근 출력의 끝 lines줄 (maxChars 안). */
    tail(lines, maxChars = 2000) {
      const all = run.recent.replace(/\r?\n$/, '').split(/\r?\n/);
      const text = all.slice(-lines).join('\n');
      return text.length <= maxChars ? text : text.slice(text.length - maxChars);
    },
  };
  let stopped = null;
  function stop(reason) {
    if (stopped || run.outcome) return;
    stopped = reason;
    killTree(child);
  }
  const timer = Number.isFinite(limitMs) ? setTimeout(() => stop('timeout'), limitMs) : null;
  const keep = (c) => {
    run.recent += c.toString();
    if (run.recent.length > RECENT_CHARS) run.recent = run.recent.slice(run.recent.length - RECENT_CHARS);
  };

  run.ended = new Promise((resolve) => {
    const finish = (outcome) => {
      if (timer) clearTimeout(timer);
      run.outcome = outcome;
      run.endedAt = Date.now();
      resolve();
    };
    child.stdout.on('data', (c) => {
      out.push(c);
      spill.push(c);
      keep(c);
    });
    child.stderr.on('data', (c) => {
      err.push(c);
      spill.push(c);
      keep(c);
    });
    child.on('error', (e) => {
      stopped = stopped || 'error';
      spill.discard();
      finish({ error: new ToolError('FAILED', `셸 실행 실패: ${e.message}`) });
    });
    child.on('close', (code) => {
      if (run.outcome) return;
      if (stopped) spill.discard();
      if (stopped === 'timeout') {
        finish({ error: new ToolError('TIMEOUT', `명령 실행 시간(${Math.round(limitMs / 1000)}초)이 초과되었습니다`) });
      } else if (stopped === 'cancel') {
        finish({ error: new ToolError('CANCELLED', '실행이 중단되었습니다') });
      } else if (stopped === 'kill') {
        finish({ error: new ToolError('CANCELLED', 'process kill로 중단했습니다') });
      } else {
        const exitCode = code ?? -1;
        const saved = spill.finish(wasCut(exitCode, out, err, ctx.maxOutputChars));
        finish({ result: shellResultJson(exitCode, out, err, ctx.maxOutputChars,
          { ...run.extra, ...(saved ? { output_file: saved.file, output_lines: saved.lines } : {}) }) });
      }
    });
  });
  return run;
}

/** 끝난 실행의 결과. 오류로 끝났으면 그 ToolError를 던진다. */
export function resultOf(run) {
  if (run.outcome.error) throw run.outcome.error;
  return run.outcome.result;
}

/** 실행 중인 백그라운드 명령의 결과 (docs/design/background-schedule-design.md 2.1). */
export function runningJson(id, run) {
  return JSON.stringify({ running: true, process_id: id, elapsed_sec: Math.floor((Date.now() - run.startedAt) / 1000),
    output_tail: run.tail(20) });
}

/**
 * shell_exec: 작업 루트에서 셸 명령 실행. 표준 입력은 닫는다.
 * 제한 시간 초과 → TIMEOUT, signal 중단 → CANCELLED. 두 경우 모두 프로세스 트리를 종료한다.
 * 결과가 잘리면 전체 출력을 .pa/out/에 저장하고 output_file·output_lines로 알린다.
 * yield_sec가 지나도 끝나지 않으면 명령은 그대로 두고 process_id를 돌려준다 (ctx.processes에 맡김).
 */
export async function shellExec(ctx, args, { signal, timeoutMs, chatId } = {}) {
  const command = requiredString(args, 'command');
  const requested = optionalPositiveInt(args, 'timeout_sec');
  const yieldSec = optionalPositiveInt(args, 'yield_sec');
  if (yieldSec !== undefined && (yieldSec > MAX_YIELD_SEC || !ctx.processes)) {
    throw invalid(ctx.processes ? `yield_sec는 1~${MAX_YIELD_SEC}이어야 합니다` : 'yield_sec를 쓸 수 없습니다');
  }
  const limitMs = Math.max(1, Math.min(timeoutMs ?? Infinity, requested ? requested * 1000 : Infinity));
  if (signal?.aborted) throw new ToolError('CANCELLED', '실행이 중단되었습니다');
  if (yieldSec !== undefined) ctx.processes.ensureRoom();

  const run = startShell(ctx, command, limitMs);
  const onAbort = () => run.stop('cancel');
  signal?.addEventListener('abort', onAbort, { once: true });
  try {
    if (yieldSec === undefined) {
      await run.ended;
      return resultOf(run);
    }
    let timer;
    const waited = new Promise((resolve) => { timer = setTimeout(resolve, yieldSec * 1000); });
    await Promise.race([run.ended, waited]);
    clearTimeout(timer);
    if (run.outcome) return resultOf(run);
    // 백그라운드로 넘긴 명령은 이 요청의 취소와 상관없이 계속 돈다
    return runningJson(ctx.processes.add(run, { chatId }), run);
  } finally {
    signal?.removeEventListener('abort', onAbort);
  }
}
