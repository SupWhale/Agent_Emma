#!/usr/bin/env node
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createRequire } from 'node:module';
import { AllowList, approvalsCommand } from '../src/allowlist.js';
import { Approver } from '../src/approval.js';
import { autoContinue } from '../src/autocontinue.js';
import { configPath, displayUrl, readConfig, resolveSettings, toWebSocketUrl, writeConfig } from '../src/config.js';
import { explain, probe } from '../src/connect.js';
import { HOST_APPROVALS, HOST_NAME, defaultHostName } from '../src/host.js';
import { toMessage } from '../src/input.js';
import { resolveShell, shellKind, workspaceKey } from '../src/platform.js';
import { SKILLS_DIR, loadSkills } from '../src/skills.js';
import { findContinueChat, formatChatTable, formatHistory, pickChat } from '../src/resume.js';
import { Session } from '../src/session.js';
import { LOCAL_TOOLS, READ_ONLY_TOOLS, ToolRunner } from '../src/tools/index.js';
import { TerminalUi, factLines, sanitize } from '../src/ui.js';
import { installedBuild, shortBuild, startAutoUpdate } from '../src/update.js';

const VERSION = createRequire(import.meta.url)('../package.json').version;

const HELP = `사용법: pa [옵션]            현재 디렉터리에서 대화형 시작
       pa -p "요청"         단발 실행 (최종 응답 출력 후 종료)
       pa chats [--all]     이 폴더의 최근 대화 목록 (--all: 전체, --search "<낱말>": 그 낱말이 나온 대화)
       pa login             서버 주소·토큰 저장 (저장 후 연결 확인)
       pa check             저장된 설정으로 서버 연결·토큰 확인
       pa host              작업 호스트: 다른 AI 에이전트가 MCP로 맡긴 작업을 이 폴더에서 실행
       pa approvals [--all] 이 폴더에서 항상 허용한 명령 목록 (--all: 모든 폴더)
       pa approvals add "<명령>"   이 폴더에서 이 명령을 항상 허용 (pa host의 caller 승인에도 적용)
       pa approvals remove <번호>  목록에서 빼기

옵션:
  -p, --print <요청>   단발 실행
  -c, --continue       이 폴더의 가장 최근 대화 이어가기
  --resume [chat_id]   대화 이어가기 (번호를 생략하면 목록에서 선택)
  --limit <n>          pa chats에서 보여줄 개수 (기본 20)
  --root <dir>         작업 디렉터리 (기본: 현재 디렉터리)
  --auto               자동 허가 모드로 시작 (기본: 매번 물어보기)
  --server <url>       서버 주소 (예: 100.x.x.x:8088, 포트를 생략하면 8088)
  --shell <path>       shell_exec에 사용할 셸
  --name <이름>        pa host: 작업을 맡기는 쪽이 지정할 이름 (기본: <컴퓨터 이름>-<폴더 이름>)
  --approve <방식>     pa host: caller(맡긴 에이전트가 승인, 기본) / local(이 터미널에서 직접 승인)
  --read-only          pa host: 읽기 도구(file_list·file_read·file_search)만 제공
  -h, --help           도움말
  -v, --version        버전

대화 중 명령: /new  /chats [all]  /resume [id]  /chat  /mode <ask|auto>  /help  /exit
키: Enter 전송 · Shift+Tab 승인 모드 전환 · Ctrl+C 요청 취소(입력 대기 중 두 번 누르면 종료)
승인 질문: [y] 승인 · [n] 거절 · [w] 이 폴더에서 이 명령 항상 승인(셸 명령) · [a] 지금부터 자동 허가.
          되돌릴 수 없는 명령(루트·홈 폴더 삭제, 디스크 포맷 등)은 승인 방식과 상관없이 실행하지 않습니다`;

const SLASH_HELP = `/new             새 대화
/chats [all]     이 폴더의 최근 대화 목록 (all: 전체)
/resume [id]     대화 이어가기 (번호를 생략하면 목록에서 선택)
/chat            현재 대화 번호
/mode ask|auto   승인 모드 (매번 물어보기 / 자동 허가). Shift+Tab으로도 전환
/exit            종료`;

function parseArgs(argv) {
  const o = { command: null, print: null, resume: null, resumePick: false, continue: false, all: false, limit: 20,
    root: null, auto: false, server: null, shell: null, name: null, approve: null, readOnly: false,
    approvalsAction: null, approvalsArg: null, search: null };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const value = () => {
      if (i + 1 >= argv.length) throw new Error(`${a} 옵션에 값이 필요합니다`);
      return argv[++i];
    };
    switch (a) {
      case 'login': o.command = 'login'; break;
      case 'check': o.command = 'check'; break;
      case 'chats': o.command = 'chats'; break;
      case 'host': o.command = 'host'; break;
      case 'approvals':
        o.command = 'approvals';
        if (argv[i + 1] === 'add' || argv[i + 1] === 'remove') {
          o.approvalsAction = argv[++i];
          if (i + 1 >= argv.length) throw new Error(`pa approvals ${o.approvalsAction}에 ${o.approvalsAction === 'add' ? '명령' : '번호'}이 필요합니다`);
          o.approvalsArg = argv[++i];
        }
        break;
      case '--name': o.name = value(); break;
      case '--approve': o.approve = value(); break;
      case '--read-only': o.readOnly = true; break;
      case '--all': o.all = true; break;
      case '--search': o.search = value(); break;
      case '--limit': o.limit = Number(value()); break;
      case '-c': case '--continue': o.continue = true; break;
      case '-p': case '--print': o.print = value(); break;
      case '--resume':
        // 다음 인자가 숫자면 그 대화, 아니면 목록에서 선택
        if (i + 1 < argv.length && /^\d+$/.test(argv[i + 1])) o.resume = Number(argv[++i]);
        else o.resumePick = true;
        break;
      case '--root': o.root = value(); break;
      case '--auto': case '--yes': o.auto = true; break;
      case '--server': o.server = value(); break;
      case '--shell': o.shell = value(); break;
      case '-h': case '--help': o.command = 'help'; break;
      case '-v': case '--version': o.command = 'version'; break;
      default: throw new Error(`알 수 없는 인자입니다: ${a}`);
    }
  }
  if (o.resume !== null && !(Number.isInteger(o.resume) && o.resume > 0)) throw new Error('--resume의 대화 번호가 올바르지 않습니다');
  if (o.approve !== null && !HOST_APPROVALS.includes(o.approve)) throw new Error('--approve는 caller 또는 local이어야 합니다');
  if (o.name !== null && !HOST_NAME.test(o.name)) throw new Error('--name은 1~40자의 문자·숫자·.·_·-여야 합니다');
  if ((o.name !== null || o.approve !== null || o.readOnly) && o.command !== 'host') {
    throw new Error('--name, --approve, --read-only는 pa host에서만 씁니다');
  }
  if (!(Number.isInteger(o.limit) && o.limit >= 1 && o.limit <= 100)) throw new Error('--limit은 1~100이어야 합니다');
  if ([o.resume !== null, o.resumePick, o.continue].filter(Boolean).length > 1) {
    throw new Error('--resume과 --continue는 함께 쓸 수 없습니다');
  }
  return o;
}

/** 입력 내용이 화면에 보이지 않는 질문 (토큰 입력용). */
function askHidden(question) {
  return new Promise((resolve) => {
    const stdin = process.stdin;
    process.stdout.write(question);
    if (!stdin.isTTY) {
      let data = '';
      stdin.setEncoding('utf8');
      stdin.on('data', (c) => { data += c; });
      stdin.on('end', () => resolve(data.split(/\r?\n/)[0]));
      return;
    }
    let value = '';
    stdin.setRawMode(true);
    stdin.resume();
    stdin.setEncoding('utf8');
    const onData = (chunk) => {
      for (const ch of chunk) {
        if (ch === '\r' || ch === '\n') {
          stdin.setRawMode(false);
          stdin.pause();
          stdin.off('data', onData);
          process.stdout.write('\n');
          resolve(value);
          return;
        }
        if (ch === '\x03') process.exit(130);
        if (ch === '\x7f' || ch === '\b') value = value.slice(0, -1);
        else value += ch;
      }
    };
    stdin.on('data', onData);
  });
}

async function askLine(question, defaultValue) {
  const { createInterface } = await import('node:readline/promises');
  const rl = createInterface({ input: process.stdin, output: process.stdout });
  const answer = await rl.question(defaultValue ? `${question} [${defaultValue}]: ` : `${question}: `);
  rl.close();
  return answer.trim() || defaultValue || '';
}

/** 연결·토큰을 확인해 결과를 출력한다. 실패면 종료 코드 1. */
async function reportProbe(url) {
  const r = await probe(url);
  console.log(r.ok ? `✓ ${explain(r)}` : `✗ ${explain(r)}`);
  if (!r.ok) process.exitCode = 1;
}

async function login() {
  const current = readConfig();
  const server = await askLine('서버 주소 (예: 100.x.x.x:8088)', current.server);
  const keepHint = current.token ? ' (Enter: 저장된 토큰 유지)' : '';
  const token = (await askHidden(`액세스 토큰${keepHint} (서버 .env의 AGENT_ACCESS_TOKEN, 입력 내용은 표시되지 않음): `))
    || current.token;
  if (!server || !token) throw new Error('서버 주소와 토큰이 모두 필요합니다');
  const url = toWebSocketUrl(server, token);   // 형식 검증
  const file = writeConfig({ ...current, server, token });
  console.log(`저장했습니다: ${file}`);
  console.log(`연결 확인 중… (${displayUrl(url)})`);
  await reportProbe(url);
}

async function check(opts) {
  const settings = resolveSettings(opts);
  if (!settings.server || !settings.token) {
    throw new Error(`서버 주소와 토큰이 없습니다. 먼저 "pa login"을 실행하세요 (설정 파일: ${configPath()})`);
  }
  const url = toWebSocketUrl(settings.server, settings.token);
  console.log(`서버: ${displayUrl(url)}`);
  await reportProbe(url);
}

/** pa chats: 세션을 시작하지 않고 목록만 조회한다. */
async function chatsCommand(opts, settings, root) {
  const quiet = { status() {}, note() {}, error: (t) => process.stderr.write(`${t}\n`), disconnected() {} };
  const session = new Session({
    url: toWebSocketUrl(settings.server, settings.token),
    runner: new ToolRunner({ root, shell: null }),
    approver: null,
    ui: quiet,
    client: {},
    reconnect: { attempts: 0, delayMs: 0 },
  });
  await connectOrExplain(session);
  try {
    const query = opts.search?.trim() || undefined;
    const { items, hasMore } = await session.listChats(opts.all
      ? { limit: opts.limit, query } : { workspaceKey: workspaceKey(root), limit: opts.limit, query });
    if (!items.length) {
      if (query) console.log(`"${query}"가 나온 대화가 없습니다.${opts.all ? '' : ' --all로 다른 폴더의 대화도 찾을 수 있습니다.'}`);
      else console.log(opts.all ? '저장된 대화가 없습니다.' : '이 폴더의 대화가 없습니다. pa chats --all로 전체를 볼 수 있습니다.');
      return;
    }
    for (const line of formatChatTable(items)) console.log(line);
    if (hasMore) console.log(`  … 더 있습니다 (--limit으로 늘려 보세요)`);
    console.log('\n이어가기: pa --resume <번호>  ·  이 폴더의 마지막 대화: pa -c');
  } finally {
    session.close();
  }
}

/**
 * pa host: 작업 호스트로 등록하고, 다른 AI 에이전트가 MCP로 맡긴 작업의 도구를 이 폴더에서 실행한다.
 * 연결이 끊기면 5초마다 계속 재연결한다. 같은 폴더에서 다른 pa host가 시작되면 끝낸다.
 */
async function hostCommand(opts, settings, root) {
  const approval = opts.approve ?? 'caller';
  const ui = new TerminalUi();
  if (approval === 'local' && !ui.tty) {
    ui.close();
    throw new Error('--approve local은 대화형 터미널에서만 됩니다 (승인을 물을 수 없음)');
  }
  const shell = resolveShell(settings.shell);
  const name = opts.name ?? defaultHostName(os.hostname(), path.basename(root));
  const allowList = new AllowList({ workspaceKey: workspaceKey(root), root });
  const session = new Session({
    url: toWebSocketUrl(settings.server, settings.token),
    runner: new ToolRunner({ root, shell }),
    approver: new Approver({ mode: 'ask', interactive: ui.tty, ui, allowList }),
    ui,
    client: { version: VERSION, workspaceName: path.basename(root), os: process.platform, shell: shell.name,
      workspaceKey: workspaceKey(root), skills: loadSkills(root) },
    reconnect: { attempts: Infinity, delayMs: 5000 },
  });
  ui.onInterrupt(() => {
    session.close();
    ui.close();
    process.exit(130);
  });
  try {
    await connectOrExplain(session);
    const registered = await session.register({ name, approval, tools: opts.readOnly ? READ_ONLY_TOOLS : LOCAL_TOOLS });
    ui.hostBanner({ name, root, approval, tools: registered.tools });
    noteSkills(ui, session.client.skills);
  } catch (e) {
    session.close();
    ui.close();
    throw e.code === 'CLIENT_NAME_TAKEN' ? new Error(e.message) : e;
  }
  const reason = await session.stopped;
  ui.error(reason);
  session.close();
  ui.close();
  process.exitCode = 1;
}

/** 엠마에게 알린 프로젝트 스킬 (.agents/skills). */
function noteSkills(ui, skills) {
  if (skills?.length) ui.note(`프로젝트 스킬 ${skills.length}개를 엠마에게 알렸습니다 (${SKILLS_DIR}: ${skills.map((s) => s.dir).join(', ')})`);
}

/** 연결. 실패하면 핸드셰이크를 직접 시도해 원인(토큰·포트·Tailscale)을 알려준다. */
async function connectOrExplain(session) {
  try {
    await session.connect();
  } catch {
    const r = await probe(session.url);
    throw new Error(r.ok ? '서버에 연결할 수 없습니다' : explain(r));
  }
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  if (opts.command === 'help') return console.log(HELP);
  if (opts.command === 'version') {
    const build = installedBuild();
    return console.log(`${VERSION} (${build ? shortBuild(build) : '저장소 링크'})`);
  }
  if (opts.command === 'login') return login();
  if (opts.command === 'check') return check(opts);
  if (opts.command === 'approvals') {
    // 서버 연결·로그인 없이 이 PC의 목록만 다룬다
    const root = path.resolve(opts.root ?? process.cwd());
    const kind = shellKind(resolveShell(resolveSettings(opts).shell).cmd);
    process.exitCode = approvalsCommand({ action: opts.approvalsAction, arg: opts.approvalsArg, all: opts.all },
      { allowList: new AllowList({ workspaceKey: workspaceKey(root), root }), shellKind: kind, out: (l) => console.log(l) });
    return;
  }

  const settings = resolveSettings(opts);
  if (!settings.server || !settings.token) {
    throw new Error(`서버 주소와 토큰이 없습니다. 먼저 "pa login"을 실행하세요 (설정 파일: ${configPath()})`);
  }
  const root = path.resolve(opts.root ?? process.cwd());
  if (!fs.existsSync(root) || !fs.statSync(root).isDirectory()) throw new Error(`디렉터리가 아닙니다: ${root}`);
  // 서버가 내보내는 새 pa를 백그라운드로 받는다 (다음 실행부터 적용). 지난 실행에서 받은 결과를 한 줄로 알린다
  const { note: updateNote } = startAutoUpdate({ server: settings.server });
  if (updateNote) process.stderr.write(`${updateNote}\n`);
  if (opts.command === 'chats') return chatsCommand(opts, settings, root);
  if (opts.command === 'host') return hostCommand(opts, settings, root);
  const key = workspaceKey(root);
  const shell = resolveShell(settings.shell);
  const runner = new ToolRunner({ root, shell });
  const interactive = opts.print === null;
  const ui = new TerminalUi();
  const approver = new Approver({ mode: opts.auto ? 'auto' : 'ask', interactive: interactive && ui.tty, ui,
    allowList: new AllowList({ workspaceKey: key, root }) });
  const session = new Session({
    url: toWebSocketUrl(settings.server, settings.token),
    runner,
    approver,
    ui,
    client: { version: VERSION, workspaceName: path.basename(root), os: process.platform, shell: shell.name,
      workspaceKey: key, skills: loadSkills(root) },
    // 대화형 터미널에서만 답변을 실시간으로 받는다 (pa -p·파이프 출력은 최종 답변만)
    live: interactive && ui.tty,
  });

  let lastInterrupt = 0;
  const promptFor = (mode) => (mode === 'auto' ? '[auto] › ' : '› ');
  ui.onToggle(() => {
    approver.toggle();
    ui.setPromptText(promptFor(approver.mode));
  });
  // 작업 중에 입력한 줄은 진행 중인 요청에 끼워 넣는다 (서버가 지원할 때, / 명령은 제외). 아니면 지금처럼 다음 입력으로 쌓는다
  ui.onBusyLine((line) => {
    const text = toMessage(line);
    if (!text || text.startsWith('/') || !session.steer(text)) return false;
    ui.note(`↪ 진행 중인 작업에 전달: ${text}`);
    return true;
  });
  ui.onInterrupt(() => {
    if (session.busy) {
      ui.note('요청을 취소합니다…');
      session.cancel();
      return;
    }
    if (Date.now() - lastInterrupt < 2000) {
      session.close();
      ui.close();
      process.exit(130);
    }
    lastInterrupt = Date.now();
    ui.note('종료하려면 Ctrl+C를 한 번 더 누르세요');
  });

  try {
    await connectOrExplain(session);
  } catch (e) {
    ui.close();
    throw e;
  }
  noteSkills(ui, session.client.skills);

  // 이어갈 대화 정하기: --resume <번호> / --continue(이 폴더의 마지막 cli 대화) / --resume(목록에서 선택)
  let chatId = opts.resume;
  if (opts.continue) {
    chatId = await findContinueChat(session, key);
    if (chatId === null) ui.note('이 폴더의 이전 대화가 없어 새 대화를 시작합니다');
  } else if (opts.resumePick) {
    if (!interactive || !ui.tty) {
      ui.close();
      throw new Error('대화 선택은 대화형 터미널에서만 됩니다. pa --resume <번호>를 쓰세요');
    }
    chatId = await pickChat(ui, (await session.listChats({ limit: 20 })).items);
  }
  await session.start(chatId);

  /** 입력 1건을 보내고 답마다 show(result)를 부른다. 결과: 마지막 결과. */
  const sendInput = async (text, show) => {
    const result = await autoContinue(await session.send(text), {
      send: (t) => session.send(t),
      isAuto: () => approver.mode === 'auto',
      changed: () => session.changedInRequest,
      showReply: show,
      ui,
    });
    if (result.type === 'reply') show(result);
    return result;
  };

  /** 이어간 대화의 직전 내용 표시. */
  const showHistory = async () => {
    try {
      const messages = await session.history(6);
      if (messages.length) {
        ui.print('── 이전 대화 ──');
        for (const line of formatHistory(messages)) ui.print(line);
        ui.print('──────────────');
      }
    } catch (e) {
      ui.error(`이전 대화를 불러오지 못했습니다: ${e.message}`);
    }
  };

  if (!interactive) {
    const result = await sendInput(opts.print, (reply) => {
      ui.stopStatus();
      process.stdout.write(`${sanitize(reply.text)}\n`);
      for (const line of factLines(reply)) process.stdout.write(`${sanitize(line)}\n`);
    });
    session.close();
    ui.close();
    if (result.type === 'reply') return;
    throw new Error(result.type === 'error' ? `[${result.code}] ${result.message}` : '요청이 중단되었습니다');
  }

  ui.header({ workspace: path.basename(root), chatId: session.chatId, mode: approver.mode });
  if (chatId !== null) await showHistory();
  for (;;) {
    const line = await ui.prompt(promptFor(approver.mode));
    if (line === null) break;
    // 붙여넣은 여러 줄(↵)은 한 메시지로 보낸다
    const text = toMessage(line);
    if (!text) continue;
    if (text.startsWith('/')) {
      const [cmd, arg] = text.split(/\s+/, 2);
      if (cmd === '/exit' || cmd === '/quit') break;
      if (cmd === '/help') {
        ui.print(SLASH_HELP);
      } else if (cmd === '/chat') {
        ui.print(`chat ${session.chatId}`);
      } else if (cmd === '/mode') {
        if (arg === 'ask' || arg === 'auto') approver.setMode(arg);
        else ui.print(`현재 모드: ${approver.mode} (/mode ask 또는 /mode auto)`);
      } else if (cmd === '/chats') {
        try {
          const { items } = await session.listChats(arg === 'all' ? { limit: 20 } : { workspaceKey: key, limit: 20 });
          if (!items.length) ui.print(arg === 'all' ? '저장된 대화가 없습니다.' : '이 폴더의 대화가 없습니다. /chats all로 전체 보기');
          for (const l of formatChatTable(items)) ui.print(l);
        } catch (e) {
          ui.error(e.message);
        }
      } else if (cmd === '/new' || cmd === '/resume') {
        try {
          let id = null;
          if (cmd === '/resume') {
            id = arg === undefined ? await pickChat(ui, (await session.listChats({ limit: 20 })).items) : Number(arg);
            if (arg !== undefined && !(Number.isInteger(id) && id > 0)) {
              ui.print('사용법: /resume [대화 번호]');
              continue;
            }
            if (id === null) continue;   // 선택 취소
          }
          // 연결 1개당 세션 1개이므로 다시 연결한다
          await session.reopen(id);
          ui.header({ workspace: path.basename(root), chatId: session.chatId, mode: approver.mode });
          if (id !== null) await showHistory();
        } catch (e) {
          ui.error(e.restoredChatId ? `${e.message} (chat ${e.restoredChatId}에서 계속합니다)` : e.message);
        }
      } else {
        ui.print(`알 수 없는 명령입니다. /help`);
      }
      continue;
    }
    const result = await sendInput(text, (reply) => ui.reply(reply.text, reply));
    if (result.type === 'reply') continue;
    if (result.type === 'error') ui.error(`[${result.code}] ${result.message}`);
    else ui.error('요청이 중단되었습니다. 다시 입력하세요.');
  }
  session.close();
  ui.close();
}

main().catch((e) => {
  process.stderr.write(`pa: ${e.message}\n`);
  process.exit(1);
});
