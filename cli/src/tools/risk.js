/**
 * 셸 명령의 위험 판정 (docs/design/approval-safety-design.md 3장).
 * 명령 글자만 본다: 따옴표·연결 기호를 해석해 명령 단위로 나눈 뒤 명령 이름과 인자로 판정한다.
 * 서버 ssh_exec의 같은 판정은 app의 tool/CommandRisk.java(POSIX)이고, 두 쪽 결과는 test/fixtures/command-risk.json으로 맞춘다.
 */

export const BLOCK_DELETE = '루트·홈·시스템 폴더를 통째로 지우는 명령';
export const BLOCK_FORMAT = '디스크·파일 시스템을 지우거나 포맷하는 명령';
export const BLOCK_DEVICE = '디스크 장치에 직접 쓰는 명령';
export const BLOCK_FORK = '포크 폭탄(프로세스를 끝없이 만드는 명령)';

const MAX_DEPTH = 3;

/** 금지 명령의 도구 결과 메시지 (서버 CommandRisk와 같음). */
export function blockedMessage(reason) {
  return `절대 실행하지 않는 명령입니다: ${reason}. 실행하지 않았습니다(변경 없음). `
    + '같은 목적의 작업을 다른 명령이나 도구로 다시 시도하지 말고, 필요하면 사용자가 직접 실행해야 한다고 알리세요';
}

/**
 * 판정. shell: posix / powershell / cmd. 결과: { blocked: 이유 또는 null, warnings: 문장[] }
 */
export function assessCommand(command, shell = 'posix') {
  const state = { blocked: null, warnings: [] };
  const text = String(command ?? '');
  textRules(text, shell, state);
  assess(text, shell, state, 0);
  return { blocked: state.blocked, warnings: state.warnings };
}

function block(state, reason) {
  if (!state.blocked) state.blocked = reason;
}

function warn(state, text) {
  if (!state.warnings.includes(text)) state.warnings.push(text);
}

function assess(text, shell, state, depth) {
  if (depth > MAX_DEPTH) return;
  const { segments, nested } = shell === 'posix' ? tokenizePosix(text) : tokenizeWin(text, shell === 'powershell');
  for (const n of nested) assess(n, shell, state, depth + 1);
  const ctx = { state, depth, shell, downloader: shell === 'posix' ? null : winDownloader(segments) };
  let prev = null;
  for (const seg of segments) {
    prev = shell === 'posix' ? posixCommand(seg, prev, ctx) : winCommand(seg, ctx);
  }
}

// ---- 글자 전체에서 찾는 것: SQL 데이터 삭제, 포크 폭탄 ----

const FORK_BOMB = /([A-Za-z_:][\w:]*)\s*\(\s*\)\s*\{\s*\1\s*\|\s*\1\s*&\s*\}\s*;?\s*\1/;
const DELETE_FROM = /\bdelete\s+from\s+/gi;

function textRules(text, shell, state) {
  if (shell === 'posix' && FORK_BOMB.test(text)) block(state, BLOCK_FORK);
  if (/\bdrop\s+table\b/i.test(text)) warn(state, 'SQL 데이터 삭제(DROP TABLE)');
  if (/\bdrop\s+(database|schema)\b/i.test(text)) warn(state, 'SQL 데이터 삭제(DROP DATABASE)');
  if (/\btruncate\s+table\b/i.test(text)) warn(state, 'SQL 데이터 삭제(TRUNCATE)');
  for (const m of text.matchAll(DELETE_FROM)) {
    const rest = text.slice(m.index + m[0].length);
    const end = rest.search(/[;"'\n]/);
    if (!/\bwhere\b/i.test(end < 0 ? rest : rest.slice(0, end))) {
      warn(state, 'SQL 데이터 삭제(DELETE FROM … WHERE 없음)');
      break;
    }
  }
}

// ---- POSIX 셸 ----

/** 짝이 맞는 ')' 위치 (open은 '(' 위치). 없으면 글자 끝. */
function closeParen(text, open) {
  let depth = 0;
  for (let k = open; k < text.length; k++) {
    const c = text[k];
    if (c === '\\') {
      k++;
    } else if (c === "'") {
      const e = text.indexOf("'", k + 1);
      if (e < 0) return text.length;
      k = e;
    } else if (c === '(') {
      depth++;
    } else if (c === ')' && --depth === 0) {
      return k;
    }
  }
  return text.length;
}

/** heredoc 본문을 건너뛴 다음 줄의 시작 위치. */
function skipHeredocs(text, pos, heredocs) {
  let p = pos;
  for (const { delim, strip } of heredocs) {
    for (;;) {
      if (p >= text.length) return text.length;
      const nl = text.indexOf('\n', p);
      const end = nl < 0 ? text.length : nl;
      let line = text.slice(p, end).replace(/\r$/, '');
      if (strip) line = line.replace(/^\t+/, '');
      p = end + 1;
      if (line === delim) break;
    }
  }
  return Math.min(p, text.length);
}

/**
 * POSIX 셸 명령을 명령 단위로 나눈다.
 * 결과: segments [{ words, redirects(> 대상), pipe(앞이 | 인지) }], nested(큰따옴표 안의 $( )·백틱 내용)
 */
export function tokenizePosix(text) {
  const segments = [];
  const nested = [];
  let words = [];
  let redirects = [];
  let pipe = false;
  let word = null;
  let role = null;            // 다음 단어의 역할: redirect(> 대상) / ignore(< 입력) / heredoc / heredoc-strip
  let heredocs = [];
  const endWord = () => {
    if (word === null) return;
    if (role === 'heredoc' || role === 'heredoc-strip') heredocs.push({ delim: word, strip: role === 'heredoc-strip' });
    else if (role === 'redirect') redirects.push(word);
    else if (role !== 'ignore') words.push(word);
    role = null;
    word = null;
  };
  const endSegment = (nextPipe) => {
    endWord();
    if (words.length || redirects.length) segments.push({ words, redirects, pipe });
    words = [];
    redirects = [];
    pipe = nextPipe;
    role = null;
  };
  const n = text.length;
  for (let i = 0; i < n; i++) {
    const ch = text[i];
    const next = text[i + 1];
    if (ch === '\\') {
      if (i + 1 < n && next !== '\n') word = (word ?? '') + next;
      i++;
    } else if (ch === "'") {
      const close = text.indexOf("'", i + 1);
      const end = close < 0 ? n : close;
      word = (word ?? '') + text.slice(i + 1, end);
      i = end;
    } else if (ch === '"') {
      let j = i + 1;
      let s = '';
      while (j < n && text[j] !== '"') {
        if (text[j] === '\\' && j + 1 < n) {
          s += text[j + 1];
          j += 2;
        } else if (text[j] === '`') {
          const k = text.indexOf('`', j + 1);
          const e = k < 0 ? n : k;
          nested.push(text.slice(j + 1, e));
          s += text.slice(j, e + 1);
          j = e + 1;
        } else if (text[j] === '$' && text[j + 1] === '(') {
          const e = closeParen(text, j + 1);
          nested.push(text.slice(j + 2, e));
          s += text.slice(j, e + 1);
          j = e + 1;
        } else {
          s += text[j];
          j++;
        }
      }
      word = (word ?? '') + s;
      i = j;
    } else if (ch === '$' && next === '{') {
      const close = text.indexOf('}', i + 2);
      const end = close < 0 ? n - 1 : close;
      word = (word ?? '') + text.slice(i, end + 1);
      i = end;
    } else if (ch === '$' && next === '(') {
      endSegment(false);
      i++;
    } else if (ch === '#' && word === null) {
      const nl = text.indexOf('\n', i);
      i = (nl < 0 ? n : nl) - 1;
    } else if (ch === '\n') {
      endSegment(false);
      if (heredocs.length) {
        i = skipHeredocs(text, i + 1, heredocs) - 1;
        heredocs = [];
      }
    } else if (ch === ' ' || ch === '\t' || ch === '\r') {
      endWord();
    } else if (ch === '>' || (ch === '&' && next === '>')) {
      if (word !== null && /^\d+$/.test(word)) word = null;
      endWord();
      if (ch === '&') i++;
      while (text[i + 1] === '>' || text[i + 1] === '|') i++;
      if (text[i + 1] === '&') {
        // >&2, >&- : 파일 설명자 복제
        i++;
        while (/[\d-]/.test(text[i + 1] ?? '')) i++;
      } else {
        role = 'redirect';
      }
    } else if (ch === '<') {
      if (word !== null && /^\d+$/.test(word)) word = null;
      endWord();
      if (next === '<' && text[i + 2] === '<') {
        i += 2;
        role = 'ignore';
      } else if (next === '<') {
        i++;
        if (text[i + 1] === '-') {
          i++;
          role = 'heredoc-strip';
        } else {
          role = 'heredoc';
        }
      } else {
        if (next === '&') {
          i++;
          while (/[\d-]/.test(text[i + 1] ?? '')) i++;
        } else {
          role = 'ignore';
        }
      }
    } else if (ch === '|') {
      if (next === '|') {
        endSegment(false);
        i++;
      } else {
        endSegment(true);
        if (next === '&') i++;
      }
    } else if (ch === '&') {
      endSegment(false);
      if (next === '&') i++;
    } else if (';(){}`'.includes(ch)) {
      endSegment(false);
    } else {
      word = (word ?? '') + ch;
    }
  }
  endSegment(false);
  return { segments, nested };
}

const ASSIGNMENT = /^[A-Za-z_][A-Za-z0-9_]*=/;
const WRAPPERS = new Set(['sudo', 'doas', 'env', 'nohup', 'nice', 'time', 'command', 'exec', 'builtin', 'timeout',
  'stdbuf', 'ionice', 'caffeinate']);
/** 감싸는 명령의 값을 받는 옵션. */
const WRAPPER_VALUE_OPTIONS = {
  sudo: new Set(['-u', '-g', '-p', '-C', '-D', '-h', '-r', '-t', '-U']),
  doas: new Set(['-u', '-C']),
  env: new Set(['-u', '-S', '-C']),
  nice: new Set(['-n']),
  timeout: new Set(['-s', '-k']),
  ionice: new Set(['-c', '-n', '-p']),
};

/** 경로를 뗀 명령 이름. */
function base(word) {
  return word.replace(/^.*[\\/]/, '');
}

/** 앞의 변수 대입과 감싸는 명령(sudo 등)을 건너뛴 실제 명령의 단어들. sudo·doas는 경고를 더한다. */
function unwrap(words, state) {
  let i = 0;
  for (;;) {
    while (i < words.length && ASSIGNMENT.test(words[i])) i++;
    if (i >= words.length) return [];
    const name = base(words[i]);
    if (!WRAPPERS.has(name)) return words.slice(i);
    if (name === 'sudo' || name === 'doas') warn(state, `관리자 권한으로 실행합니다(${name})`);
    i++;
    while (i < words.length && words[i].startsWith('-')) {
      const opt = words[i++];
      if (opt === '--') break;
      if (WRAPPER_VALUE_OPTIONS[name]?.has(opt)) i++;
    }
    if (name === 'timeout' && i < words.length) i++;   // 시간
  }
}

/** 옵션이 아닌 인자 ('--' 뒤는 모두). */
function operands(args) {
  const out = [];
  let rest = false;
  for (const a of args) {
    if (rest || a === '-' || !a.startsWith('-')) out.push(a);
    else if (a === '--') rest = true;
  }
  return out;
}

function listTargets(targets) {
  return targets.slice(0, 3).join(', ') + (targets.length > 3 ? ', …' : '');
}

function recursiveDelete(state, label, targets) {
  warn(state, `재귀 삭제(${label})${targets.length ? `: ${listTargets(targets)}` : ''}`);
}

/** 루트·홈·시스템 폴더 (끝의 /, /*, /.를 뗀 뒤 비교). */
const POSIX_TOP = new Set(['bin', 'boot', 'dev', 'etc', 'home', 'lib', 'lib32', 'lib64', 'libx32', 'opt', 'proc',
  'root', 'sbin', 'srv', 'sys', 'usr', 'var', 'snap', 'mnt', 'media', 'system', 'library', 'applications', 'users',
  'volumes', 'private', 'cores']);

export function protectedPosix(target) {
  let s = target.trim();
  if (s === '') return false;
  const absolute = s.startsWith('/');
  for (;;) {
    const t = s.replace(/\/\*$/, '').replace(/\/\.$/, '').replace(/\/+$/, '');
    if (t === s) break;
    s = t;
  }
  if (s === '') return absolute;
  if (s === '~' || s === '$HOME' || s === '${HOME}') return true;
  if (/^\/[^/]+$/.test(s) && POSIX_TOP.has(s.slice(1).toLowerCase())) return true;
  return /^\/(home|users)\/[^/]+$/i.test(s);
}

const DISK_DEVICE = /^\/dev\/(sd[a-z]|hd[a-z]|vd[a-z]|xvd[a-z]|nvme\d|mmcblk\d|disk\d|rdisk\d|md\d|dm-\d|mapper\/)/;
const SHELLS = new Set(['sh', 'bash', 'zsh', 'dash', 'ksh']);
const PIPE_TARGETS = new Set([...SHELLS, 'python', 'python3', 'node', 'perl', 'ruby']);
const DISKUTIL_ERASE = new Set(['erasedisk', 'erasevolume', 'partitiondisk', 'zerodisk', 'randomdisk', 'secureerase',
  'reformat']);

function isFormatCommand(cmd) {
  return cmd === 'mkfs' || cmd.startsWith('mkfs.') || cmd === 'mke2fs' || cmd === 'wipefs' || cmd.startsWith('newfs');
}

/** sh -c "…"의 명령 글자. -c가 든 짧은 옵션 묶음(-c, -lc, -ec) 다음 인자. */
function shellCommandArg(args) {
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (!a.startsWith('-') || a.startsWith('--')) return null;
    if (a.includes('c')) return args.slice(i + 1).find((x) => !x.startsWith('-')) ?? null;
  }
  return null;
}

/** 명령 한 단위 판정. 결과: 명령 이름 (다음 파이프 판정용) */
function posixCommand(seg, prev, ctx) {
  const { state } = ctx;
  for (const r of seg.redirects) if (DISK_DEVICE.test(r)) block(state, BLOCK_DEVICE);
  const words = unwrap(seg.words, state);
  if (words.length === 0) return null;
  const cmd = base(words[0]);
  analyzePosix(cmd, words.slice(1), ctx);
  if (seg.pipe && (prev === 'curl' || prev === 'wget') && (PIPE_TARGETS.has(cmd) || /^python\d/.test(cmd))) {
    warn(state, `내려받은 스크립트를 바로 실행합니다(${prev} | ${cmd})`);
  }
  return cmd;
}

function analyzePosix(cmd, args, ctx) {
  const { state, depth } = ctx;
  if (isFormatCommand(cmd)) {
    block(state, BLOCK_FORMAT);
    return;
  }
  switch (cmd) {
    case 'rm': {
      const targets = operands(args);
      if (args.includes('--no-preserve-root')) block(state, BLOCK_DELETE);
      const recursive = args.some((a) => a === '--recursive' || (/^-[a-zA-Z]*[rR]/.test(a) && !a.startsWith('--')));
      if (!recursive) return;
      if (targets.some(protectedPosix)) block(state, BLOCK_DELETE);
      else recursiveDelete(state, 'rm -r', targets);
      return;
    }
    case 'find': {
      const starts = [];
      for (const a of args) {
        if (a.startsWith('-') || a === '(' || a === '!') break;
        starts.push(a);
      }
      if (args.includes('-delete')) {
        if (starts.some(protectedPosix)) block(state, BLOCK_DELETE);
        else warn(state, 'find -delete: 찾은 파일을 지웁니다');
      }
      const exec = args.findIndex((a) => ['-exec', '-execdir', '-ok', '-okdir'].includes(a));
      const sub = exec >= 0 ? args.slice(exec + 1).filter((a) => a !== ';' && a !== '+') : [];
      if (sub.length) analyzePosix(base(sub[0]), sub.slice(1), ctx);
      return;
    }
    case 'dd':
      if (args.some((a) => a.startsWith('of=') && DISK_DEVICE.test(a.slice(3)))) block(state, BLOCK_DEVICE);
      return;
    case 'shred':
      if (operands(args).some((a) => DISK_DEVICE.test(a))) block(state, BLOCK_DEVICE);
      return;
    case 'diskutil':
      if (DISKUTIL_ERASE.has((operands(args)[0] ?? '').toLowerCase())) block(state, BLOCK_FORMAT);
      return;
    case 'eval':
      warn(state, 'eval: 만든 문자열을 명령으로 실행합니다');
      assess(args.join(' '), 'posix', state, depth + 1);
      return;
    case 'shutdown': case 'reboot': case 'halt': case 'poweroff':
      warn(state, `시스템 종료·재시작(${cmd})`);
      return;
    case 'init':
      if (args[0] === '0' || args[0] === '6') warn(state, `시스템 종료·재시작(init ${args[0]})`);
      return;
    case 'systemctl': {
      const sub = operands(args)[0];
      if (['reboot', 'poweroff', 'halt', 'kexec'].includes(sub)) warn(state, `시스템 종료·재시작(systemctl ${sub})`);
      if (['stop', 'disable', 'mask'].includes(sub)) warn(state, `서비스 중지(systemctl ${sub})`);
      return;
    }
    case 'service':
      if (operands(args)[1] === 'stop') warn(state, '서비스 중지(service stop)');
      return;
    case 'kill':
      if (args.some((a, i) => a === '-9' || /^-(SIG)?KILL$/i.test(a)
        || (a === '-s' && /^((SIG)?KILL|9)$/i.test(args[i + 1] ?? '')))) {
        warn(state, '프로세스 강제 종료(kill -9)');
      }
      return;
    case 'pkill': case 'killall':
      warn(state, `프로세스 강제 종료(${cmd})`);
      return;
    case 'chmod':
      if (args.some((a) => /^(0?777|0?666|[ugo]*a[ugo]*\+w|[ug]*o[ug]*\+w)$/.test(a))) {
        warn(state, '모든 사용자에게 쓰기 권한을 줍니다(chmod 777)');
      }
      return;
    default:
      if (SHELLS.has(cmd)) {
        const inner = shellCommandArg(args);
        if (inner !== null) assess(inner, 'posix', state, depth + 1);
        return;
      }
      commonRules(cmd, args, ctx);
  }
}

// ---- 셸과 무관한 규칙: git, docker, 인라인 코드, 다른 셸 호출 ----

function gitRules(args, state) {
  let i = 0;
  while (i < args.length && args[i].startsWith('-')) {
    i += ['-C', '-c', '--git-dir', '--work-tree', '--namespace', '--exec-path'].includes(args[i]) ? 2 : 1;
  }
  const sub = args[i];
  const rest = args.slice(i + 1);
  if (sub === 'push' && rest.some((a) => a === '--force' || a.startsWith('--force-with-lease')
    || /^-[a-zA-Z]*f[a-zA-Z]*$/.test(a) || (a.startsWith('+') && a.length > 1))) {
    warn(state, 'git push --force: 원격 저장소의 기록을 덮어씁니다');
  }
  if (sub === 'reset' && rest.includes('--hard')) warn(state, 'git reset --hard: 커밋하지 않은 변경을 버립니다');
  if (sub === 'clean' && rest.some((a) => a === '--force' || /^-[a-zA-Z]*f[a-zA-Z]*$/.test(a))) {
    warn(state, 'git clean -f: 추적하지 않는 파일을 지웁니다');
  }
}

function composeDownWithVolumes(words) {
  const down = words.indexOf('down');
  return down >= 0 && words.slice(down + 1).some((a) => a === '--volumes' || /^-[a-z]*v[a-z]*$/.test(a));
}

function dockerRules(cmd, args, state) {
  const words = args.map((a) => a.toLowerCase());
  if (cmd === 'docker-compose' || cmd === 'podman-compose') {
    if (composeDownWithVolumes(words)) warn(state, 'compose down -v: 볼륨(데이터)까지 지웁니다');
    return;
  }
  const first = operands(words).slice(0, 2);
  if (first.includes('prune')) warn(state, 'docker prune: 쓰지 않는 컨테이너·이미지·볼륨을 지웁니다');
  if (first[0] === 'volume' && (first[1] === 'rm' || first[1] === 'remove')) warn(state, 'docker volume rm: 볼륨(데이터)을 지웁니다');
  if (first[0] === 'compose' && composeDownWithVolumes(words)) warn(state, 'compose down -v: 볼륨(데이터)까지 지웁니다');
}

/** 인라인 코드 옵션 (그 옵션 뒤의 글자가 코드). */
const INLINE_FLAGS = {
  python: (a) => a === '-c',
  node: (a) => ['-e', '--eval', '-p', '--print'].includes(a),
  ruby: (a) => /^-[a-zA-Z]*e$/.test(a),
  perl: (a) => /^-[a-zA-Z]*[eE]$/.test(a),
  php: (a) => a === '-r',
  osascript: (a) => a === '-e',
};

function inlineRules(cmd, args, state) {
  const key = /^python(\d+(\.\d+)?)?$/.test(cmd) ? 'python' : cmd;
  const test = INLINE_FLAGS[key];
  if (!test) return;
  for (const a of args) {
    if (!a.startsWith('-')) return;   // 스크립트 파일 이름 뒤는 스크립트의 인자
    if (test(a)) {
      warn(state, `인라인 코드 실행(${cmd} ${a}): 코드 내용은 검사하지 않습니다`);
      return;
    }
  }
}

/** pwsh·powershell 실행: -EncodedCommand는 경고, -Command는 안의 명령을 판정. */
function powershellInvocation(args, ctx) {
  for (let i = 0; i < args.length; i++) {
    const a = args[i].toLowerCase();
    if (!a.startsWith('-')) {
      return;   // 스크립트 파일
    }
    if (['-encodedcommand', '-enc', '-ec', '-e', '-en', '-encodedc'].includes(a) || a.startsWith('-encodedcom')) {
      warn(ctx.state, '인코딩된 명령(-EncodedCommand): 내용을 검사하지 못합니다');
      return;
    }
    if (a === '-c' || (a.length >= 3 && '-command'.startsWith(a))) {
      assess(args.slice(i + 1).join(' '), 'powershell', ctx.state, ctx.depth + 1);
      return;
    }
    if (a === '-file' || a === '-f') return;
    if (['-executionpolicy', '-ex', '-ep', '-workingdirectory', '-wd', '-outputformat', '-of', '-inputformat',
      '-if', '-windowstyle', '-w', '-configurationname', '-version', '-v'].includes(a)) i++;
  }
}

function commonRules(cmd, args, ctx) {
  const lower = cmd.toLowerCase().replace(/\.(exe|cmd|bat|com)$/, '');
  switch (lower) {
    case 'git':
      gitRules(args, ctx.state);
      return;
    case 'docker': case 'podman': case 'docker-compose': case 'podman-compose':
      dockerRules(lower, args, ctx.state);
      return;
    case 'pwsh': case 'powershell':
      powershellInvocation(args, ctx);
      return;
    case 'cmd': {
      const i = args.findIndex((a) => /^\/[ck]$/i.test(a));
      if (i >= 0) assess(args.slice(i + 1).join(' '), 'cmd', ctx.state, ctx.depth + 1);
      return;
    }
    default:
      inlineRules(lower, args, ctx.state);
  }
}

// ---- PowerShell·cmd ----

/**
 * PowerShell·cmd 명령을 명령 단위로 나눈다. 리디렉션 대상은 버린다.
 * PowerShell: 작은따옴표('' 이스케이프), 큰따옴표(백틱 이스케이프, $( ) 안은 따로 판정), 백틱, #·<# #> 주석, $( )·@( )
 * cmd: 큰따옴표, ^ 이스케이프
 */
export function tokenizeWin(text, ps) {
  const segments = [];
  const nested = [];
  let words = [];
  let word = null;
  let ignoreNext = false;
  const endWord = () => {
    if (word === null) return;
    if (!ignoreNext) words.push(word);
    ignoreNext = false;
    word = null;
  };
  const endSegment = () => {
    endWord();
    if (words.length) segments.push({ words });
    words = [];
    ignoreNext = false;
  };
  const n = text.length;
  for (let i = 0; i < n; i++) {
    const ch = text[i];
    const next = text[i + 1];
    if ((ps && ch === '`') || (!ps && ch === '^')) {
      if (i + 1 < n && next !== '\n' && next !== '\r') word = (word ?? '') + next;
      i++;
    } else if (ps && ch === "'") {
      let j = i + 1;
      let s = '';
      while (j < n) {
        if (text[j] === "'" && text[j + 1] === "'") {
          s += "'";
          j += 2;
        } else if (text[j] === "'") {
          break;
        } else {
          s += text[j++];
        }
      }
      word = (word ?? '') + s;
      i = j;
    } else if (ch === '"') {
      let j = i + 1;
      let s = '';
      while (j < n) {
        if (ps && text[j] === '`' && j + 1 < n) {
          s += text[j + 1];
          j += 2;
        } else if (ps && text[j] === '"' && text[j + 1] === '"') {
          s += '"';
          j += 2;
        } else if (text[j] === '"') {
          break;
        } else if (ps && text[j] === '$' && text[j + 1] === '(') {
          const e = closeParen(text, j + 1);
          nested.push(text.slice(j + 2, e));
          s += text.slice(j, e + 1);
          j = e + 1;
        } else {
          s += text[j++];
        }
      }
      word = (word ?? '') + s;
      i = j;
    } else if (ps && ch === '$' && next === '{') {
      const close = text.indexOf('}', i + 2);
      const end = close < 0 ? n - 1 : close;
      word = (word ?? '') + text.slice(i, end + 1);
      i = end;
    } else if (ps && (ch === '$' || ch === '@') && next === '(') {
      endSegment();
      i++;
    } else if (ps && ch === '<' && next === '#') {
      const close = text.indexOf('#>', i + 2);
      i = close < 0 ? n : close + 1;
    } else if (ps && ch === '#' && word === null) {
      const nl = text.indexOf('\n', i);
      i = (nl < 0 ? n : nl) - 1;
    } else if (ch === '>' || ch === '<') {
      if (word !== null && /^(\d+|\*)$/.test(word)) word = null;
      endWord();
      while (text[i + 1] === '>') i++;
      if (text[i + 1] === '&') {
        i++;
        while (/\d/.test(text[i + 1] ?? '')) i++;
      } else {
        ignoreNext = true;
      }
    } else if (ch === ' ' || ch === '\t' || ch === '\r' || (ps && ch === ',')) {
      endWord();
    } else if ('\n;|&(){}'.includes(ch)) {
      endSegment();
    } else {
      word = (word ?? '') + ch;
    }
  }
  endSegment();
  return { segments, nested };
}

const PS_ALIASES = {
  rm: 'remove-item', del: 'remove-item', erase: 'remove-item', rd: 'remove-item', rmdir: 'remove-item',
  ri: 'remove-item', iex: 'invoke-expression', iwr: 'invoke-webrequest', irm: 'invoke-restmethod',
  kill: 'stop-process', spps: 'stop-process', saps: 'start-process', start: 'start-process',
};
const DOWNLOADERS = new Set(['invoke-webrequest', 'invoke-restmethod', 'curl', 'wget']);
const FORMAT_CMDLETS = new Set(['format-volume', 'clear-disk', 'initialize-disk', 'remove-partition', 'diskpart']);

function winName(word) {
  return base(word).toLowerCase().replace(/\.(exe|cmd|bat|com)$/, '');
}

/** 같은 명령 안의 내려받기 명령 (iex와 함께 쓰이면 경고). 쓴 그대로의 이름. */
function winDownloader(segments) {
  for (const seg of segments) {
    const name = winName(seg.words[0]);
    if (DOWNLOADERS.has(PS_ALIASES[name] ?? name)) return base(seg.words[0]);
  }
  return null;
}

const WIN_PROTECTED_VARS = new Set(['~', '$home', '$env:userprofile', '$env:systemdrive', '$env:homedrive',
  '$env:homepath', '$env:windir', '$env:systemroot', '$env:programfiles', '${env:programfiles(x86)}',
  '$env:programdata', '$env:appdata', '$env:localappdata', '%userprofile%', '%systemdrive%', '%homedrive%',
  '%homepath%', '%windir%', '%systemroot%', '%programfiles%', '%programfiles(x86)%', '%programdata%', '%appdata%',
  '%localappdata%']);

export function protectedWindows(target) {
  if (target.startsWith('/') && protectedPosix(target)) return true;   // macOS·Linux의 pwsh
  let s = target.trim().replace(/\//g, '\\');
  if (s === '') return false;
  const atRoot = s.startsWith('\\');
  for (;;) {
    const t = s.replace(/\\\*$/, '').replace(/\\\.$/, '').replace(/\\+$/, '');
    if (t === s) break;
    s = t;
  }
  const l = s.toLowerCase();
  if (l === '') return atRoot;
  if (/^[a-z]:$/.test(l) || WIN_PROTECTED_VARS.has(l)) return true;
  const p = l.replace(/^(\$env:(systemdrive|homedrive)|%(systemdrive|homedrive)%)/, 'c:');
  return /^[a-z]:\\(windows|users|program files|program files \(x86\)|programdata)$/.test(p)
    || /^[a-z]:\\users\\[^\\]+$/.test(p);
}

/** Remove-Item·rd·del의 경로 인자 (cmd 스위치 /s, 값을 받는 매개변수의 값은 뺌). */
function removeTargets(args) {
  const targets = [];
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (/^\/[a-z](:.*)?$/i.test(a)) continue;
    if (a.startsWith('-')) {
      const name = a.slice(1).split(':')[0].toLowerCase();
      if (['path', 'literalpath', 'lp', 'pspath'].includes(name) || (name.length >= 2 && 'path'.startsWith(name))) {
        if (i + 1 < args.length) targets.push(args[++i]);
      } else if (['filter', 'include', 'exclude', 'credential', 'stream'].some((v) => name.length >= 2 && v.startsWith(name))) {
        i++;
      }
      continue;
    }
    targets.push(a);
  }
  return targets;
}

function winCommand(seg, ctx) {
  const { state, depth } = ctx;
  let words = seg.words;
  if (words.length >= 2 && words[0].startsWith('$') && words[1] === '=') words = words.slice(2);
  if (words.length === 0) return null;
  let name = winName(words[0]);
  let args = words.slice(1);
  if (name === 'sudo') {
    warn(state, '관리자 권한으로 실행합니다(sudo)');
    if (args.length === 0) return null;
    name = winName(args[0]);
    args = args.slice(1);
  }
  const canon = PS_ALIASES[name] ?? name;
  const typed = base(words[0]);
  if (FORMAT_CMDLETS.has(canon)) {
    block(state, BLOCK_FORMAT);
    return canon;
  }
  switch (canon) {
    case 'remove-item': {
      const cmdSwitch = args.some((a) => /^\/s$/i.test(a));
      const recursive = cmdSwitch || args.some((a) => /^-r(e(c(u(r(s(e)?)?)?)?)?)?(:\$true)?$/i.test(a));
      if (!recursive) return canon;
      const targets = removeTargets(args);
      if (targets.some(protectedWindows)) block(state, BLOCK_DELETE);
      else recursiveDelete(state, cmdSwitch ? `${name} /s` : 'Remove-Item -Recurse', targets);
      return canon;
    }
    case 'format':
      if (args.some((a) => /^[a-z]:\\?$/i.test(a))) block(state, BLOCK_FORMAT);
      return canon;
    case 'invoke-expression':
      if (ctx.downloader) warn(state, `내려받은 스크립트를 바로 실행합니다(${ctx.downloader} | ${typed})`);
      else warn(state, 'Invoke-Expression: 만든 문자열을 명령으로 실행합니다');
      return canon;
    case 'restart-computer': case 'stop-computer': case 'shutdown':
      warn(state, `시스템 종료·재시작(${typed})`);
      return canon;
    case 'stop-service':
      warn(state, `서비스 중지(${typed})`);
      return canon;
    case 'net': case 'net1': case 'sc':
      if ((args[0] ?? '').toLowerCase() === 'stop') warn(state, `서비스 중지(${name === 'net1' ? 'net' : name} stop)`);
      return canon;
    case 'stop-process':
      warn(state, `프로세스 강제 종료(${typed})`);
      return canon;
    case 'taskkill':
      if (args.some((a) => /^[/-]f$/i.test(a))) warn(state, '프로세스 강제 종료(taskkill /f)');
      return canon;
    case 'start-process': {
      const i = args.findIndex((a) => /^-verb(:runas)?$/i.test(a));
      if (i >= 0 && (/:runas$/i.test(args[i]) || /^runas$/i.test(args[i + 1] ?? ''))) {
        warn(state, '관리자 권한으로 실행합니다(RunAs)');
      }
      return canon;
    }
    default:
      if (SHELLS.has(name)) {
        const inner = shellCommandArg(args);
        if (inner !== null) assess(inner, 'posix', state, depth + 1);
        return canon;
      }
      commonRules(name, args, ctx);
      return canon;
  }
}
