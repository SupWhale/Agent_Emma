import { spawn, spawnSync } from 'node:child_process';
import { ToolError } from './errors.js';
import { optionalPositiveInt, requiredString } from './args.js';
import { diffLines, unifiedDiff } from './diff.js';
import { planEdit, planWrite, whitespaceWarning } from './files.js';
import { assessCommand, blockedMessage } from './risk.js';
import { syntaxError } from './syntax.js';
import { shellEnv } from '../platform.js';

/** 미리보기 diff 최대 길이. 넘으면 자르고 diff_truncated로 표시한다. */
export const MAX_DIFF_CHARS = 40_000;
const SHELL_CHECK_TIMEOUT_MS = 15_000;
const SAMPLE_CHARS = 80;

/**
 * tool.check: 위험 도구를 실행하지 않고 미리 확인한다 (작업 호스트, 요청자 승인 전).
 * 실행해도 실패할 작업(old_str 불일치, 셸 구문 오류 등)이면 ToolError를 던진다. 서버는 승인을 묻지 않고 모델에 돌려준다.
 * 결과: { diff?, diff_truncated?, warnings: string[], read_only? }
 */
export async function checkTool(name, args, runner) {
  switch (name) {
    case 'file_edit': return checkEdit(runner.paths, args);
    case 'file_write': return checkWrite(runner.paths, args, runner.reads);
    case 'shell_exec': return checkShell(runner, args);
    default:
      throw new ToolError('UNKNOWN_TOOL', `미리 확인할 수 없는 도구입니다: ${name}`);
  }
}

function withDiff(diff, warnings) {
  if (diff.length <= MAX_DIFF_CHARS) return { diff, warnings };
  return { diff: `${diff.slice(0, MAX_DIFF_CHARS)}\n...`, diff_truncated: true, warnings };
}

function sample(line) {
  const t = line.trim();
  return t.length <= SAMPLE_CHARS ? t : `${t.slice(0, SAMPLE_CHARS)}…`;
}

/** 쓰기 전 구문 검사 경고 (쓰면 깨지는 JSON·Python). */
export function syntaxWarning(rel, content) {
  const error = syntaxError(rel, content);
  return error ? `쓰면 ${error}` : null;
}

function checkEdit(paths, args) {
  const plan = planEdit(paths, args);
  const warnings = [whitespaceWarning(plan), ...editWarnings(plan), syntaxWarning(plan.rel, plan.updated)];
  return withDiff(unifiedDiff(plan.original, plan.updated, plan.rel), warnings.filter(Boolean));
}

function checkWrite(paths, args, reads) {
  const plan = planWrite(paths, args, reads);
  const warnings = [];
  const after = plan.after;
  if (plan.append) {
    if (plan.previous && !plan.previous.endsWith('\n')) {
      warnings.push('기존 파일이 줄바꿈으로 끝나지 않아, 이어 쓴 첫 줄이 기존 마지막 줄에 붙습니다');
    }
  } else if (plan.previous) {
    const before = plan.previous.split('\n').length;
    warnings.push(`기존 파일(${before}줄)을 통째로 덮어씁니다(→ ${plan.content.split('\n').length}줄). `
      + '일부만 바꾸는 것이면 file_edit가 맞습니다');
  }
  warnings.push(...placeholderWarnings(plan.content.split('\n'), new Set((plan.previous ?? '').split('\n').map((l) => l.trim()))));
  const syntax = syntaxWarning(plan.rel, after);
  if (syntax) warnings.push(syntax);
  return withDiff(unifiedDiff(plan.previous, after, plan.rel), warnings);
}

/** 앞뒤 줄바꿈 하나씩을 뺀 줄 목록. */
function coreLines(s) {
  let t = s;
  if (t.startsWith('\n')) t = t.slice(1);
  if (t.endsWith('\n')) t = t.slice(0, -1);
  return t === '' ? [] : t.split('\n');
}

const same = (a, b) => a.length === b.length && a.every((x, i) => x === b[i]);
const significant = (lines) => lines.join('').replace(/\s/g, '').length >= 6
  || (lines.length >= 2 && lines.some((l) => l.trim() !== ''));

/** 줄의 이름: 앞의 공백·기호를 뺀 뒤 처음 나오는 식별자(점으로 이은 것 포함). 없으면 줄 전체 (서버 TextDiff.lineKey와 같음). */
const LINE_KEY = /^[^\p{L}\p{N}_$]*([\p{L}\p{N}_$]+(?:\.[\p{L}\p{N}_$]+)*)/u;
export function lineKey(line) {
  const t = line.trim();
  return LINE_KEY.exec(t)?.[1] ?? t;
}

/**
 * file_edit 경고 (검토자가 놓치기 쉬운 실수):
 * old_str 바로 앞·뒤 줄을 new_str에 다시 넣어 생기는 중복, 지워지는 기존 줄, 들여쓰기만 바뀐 줄, 자리표시자.
 * oldStr이 ''이면 끼워 넣기(first는 넣는 자리, 줄의 처음)다.
 */
export function editWarnings({ original, first, oldStr, newStr }) {
  const warnings = [];
  const insert = oldStr === '';
  const place = insert ? '넣는 자리' : 'old_str';
  const end = first + oldStr.length;
  const oldLines = coreLines(oldStr);
  const newLines = coreLines(newStr);

  // old_str이 줄 끝에서 끝나면(끼워 넣기면 넣는 자리부터), 그 뒤 줄들
  let following = null;
  if (oldStr.endsWith('\n') || (insert && end < original.length)) following = original.slice(end).split('\n');
  else if (end === original.length) following = [];
  else if (original[end] === '\n') following = original.slice(end + 1).split('\n');
  if (following) {
    for (let k = Math.min(5, newLines.length, following.length); k >= 1; k--) {
      const tail = newLines.slice(-k);
      if (same(tail, following.slice(0, k)) && !same(oldLines.slice(-k), tail) && significant(tail)) {
        warnings.push(`new_str 끝 ${k}줄이 ${place} 바로 뒤의 기존 줄과 같아, 적용하면 중복됩니다: \`${sample(tail[0])}\``);
        break;
      }
    }
  }
  // old_str이 줄 처음에서 시작하면, 그 앞 줄들 (끼워 넣기면 넣는 자리 앞, 줄바꿈 없이 끝나는 파일 끝이면 마지막 줄까지)
  let preceding = null;
  const before = original.slice(0, first);
  if (insert) preceding = before === '' ? [] : (before.endsWith('\n') ? before.slice(0, -1) : before).split('\n');
  else if (oldStr.startsWith('\n')) preceding = before === '' ? [] : before.split('\n');
  else if (first === 0) preceding = [];
  else if (before.endsWith('\n')) preceding = before.slice(0, -1).split('\n');
  if (preceding) {
    for (let k = Math.min(5, newLines.length, preceding.length); k >= 1; k--) {
      const head = newLines.slice(0, k);
      if (same(head, preceding.slice(-k)) && !same(oldLines.slice(0, k), head) && significant(head)) {
        warnings.push(`new_str 앞 ${k}줄이 ${place} 바로 앞의 기존 줄과 같아, 적용하면 중복됩니다: \`${sample(head[0])}\``);
        break;
      }
    }
  }

  const ops = diffLines(oldLines, newLines);
  if (newLines.length > 0) {
    // 지워지는 줄: new_str 어디에도 없고, 같은 바뀐 묶음의 새 줄 중 같은 이름(lineKey)으로 시작하는 줄도 없는 줄.
    // 이름이 같으면 고친 줄로 본다. 다른 이름의 줄들로 바뀌면 끼워 넣기를 바꾸기로 한 실수일 수 있어 알린다.
    // 한 줄을 한 줄로 바꾼 묶음은 흔한 정상 수정과 모양이 같아 알리지 않는다(diff로 보임)
    const kept = new Set(newLines.map((l) => l.trim()));
    const removed = [];
    for (let i = 0; i < ops.length;) {
      if (ops[i].op === ' ') {
        i++;
        continue;
      }
      let j = i;
      while (j < ops.length && ops[j].op !== ' ') j++;
      const del = ops.slice(i, j).filter((o) => o.op === '-' && o.line.trim() !== '').map((o) => o.line);
      const add = ops.slice(i, j).filter((o) => o.op === '+' && o.line.trim() !== '').map((o) => o.line);
      if (!(del.length === 1 && add.length === 1)) {
        const addedKeys = new Set(add.map(lineKey));
        removed.push(...del.filter((l) => !kept.has(l.trim()) && !addedKeys.has(lineKey(l))));
      }
      i = j;
    }
    if (removed.length > 0) {
      warnings.push(`old_str에 있던 줄 ${removed.length}개가 new_str에서 빠져 지워집니다: `
        + removed.slice(0, 3).map((l) => `\`${sample(l)}\``).join(', '));
    }
  }
  // 바뀐 묶음 안에서 내용은 같고 들여쓰기만 다른 줄
  const indent = [];
  for (let i = 0; i < ops.length;) {
    if (ops[i].op === ' ') {
      i++;
      continue;
    }
    let j = i;
    while (j < ops.length && ops[j].op !== ' ') j++;
    const del = ops.slice(i, j).filter((o) => o.op === '-').map((o) => o.line);
    const add = ops.slice(i, j).filter((o) => o.op === '+').map((o) => o.line);
    for (const d of del) {
      if (d.trim() !== '' && add.some((a) => a !== d && a.trim() === d.trim())) indent.push(d);
    }
    i = j;
  }
  if (indent.length > 0) {
    warnings.push(`들여쓰기만 바뀐 줄 ${indent.length}개: ${indent.slice(0, 3).map((l) => `\`${sample(l)}\``).join(', ')}`);
  }
  warnings.push(...placeholderWarnings(newLines, new Set(oldLines.map((l) => l.trim()))));
  return warnings;
}

/** 실제 코드 대신 들어간 것으로 보이는 줄: "...", "… (rest of the function)", "// existing code", "(이하 생략)" 등. */
const PLACEHOLDER = new RegExp([
  String.raw`^\s*(?:(?:\/\/|#|;|--|\/\*+|\*|<!--|')\s*)?(?:\.{3}|…)(?![\w$\[{(.])`,
  String.raw`\b(?:rest of (?:the )?(?:code|function|file|class|method|script)|existing code|remaining code|unchanged code)\b`,
  String.raw`(?:이하|나머지|기존)\s*(?:코드\s*)?(?:생략|동일|그대로)`,
].join('|'), 'i');

function placeholderWarnings(lines, existing) {
  const found = lines.filter((l) => PLACEHOLDER.test(l) && !existing.has(l.trim()));
  if (found.length === 0) return [];
  return [`자리표시자로 보이는 줄이 있습니다(실제 코드가 지워질 수 있음): \`${sample(found[0])}\``];
}

/** 셸 명령 확인: 금지 명령이면 BLOCKED, 위험 경고는 구문·없는 명령 경고보다 앞에 둔다. */
async function checkShell(runner, args) {
  const command = requiredString(args, 'command');
  optionalPositiveInt(args, 'timeout_sec');
  const shell = runner.shell;
  const risk = assessCommand(command, shell?.kind ?? 'posix');
  if (risk.blocked) throw new ToolError('BLOCKED', blockedMessage(risk.blocked));
  let result = { warnings: [], read_only: false };
  if (shell?.kind === 'powershell') result = await checkPowerShell(shell, command, runner.root);
  else if (shell?.kind === 'posix') result = checkPosix(shell, command, runner.root);
  return { ...result, warnings: [...risk.warnings, ...result.warnings] };
}

// ---- PowerShell: 구문(Parser.ParseInput), 없는 명령(Get-Command), 읽기 전용 여부(AST 허용 목록) ----

/** 읽기 전용으로 보는 cmdlet (별칭은 실제 이름으로 바꿔 비교). */
const PS_READ_ONLY = ['Get-Content', 'Get-ChildItem', 'Get-Item', 'Get-ItemProperty', 'Get-Location', 'Get-FileHash',
  'Get-Date', 'Get-Process', 'Get-Service', 'Get-Command', 'Get-Member', 'Get-Variable', 'Get-Host', 'Get-PSDrive',
  'Get-Acl', 'Get-CimInstance', 'Get-Culture', 'Get-Module', 'Get-WinEvent', 'Get-Unique', 'Test-Path',
  'Resolve-Path', 'Split-Path', 'Join-Path', 'Select-String', 'Select-Object', 'Where-Object', 'ForEach-Object',
  'Sort-Object', 'Group-Object', 'Measure-Object', 'Compare-Object', 'Format-Table', 'Format-List', 'Format-Wide',
  'Format-Custom', 'Out-String', 'Out-Host', 'Write-Output', 'Write-Host', 'ConvertTo-Json', 'ConvertFrom-Json',
  'ConvertTo-Csv', 'ConvertFrom-Csv', 'Import-Csv', 'Start-Sleep'];
/** 읽기 전용으로 보는 메서드 호출 (문자열·경로·수학·파일 읽기). */
const PS_SAFE_METHODS = ['ToString', 'ToUpper', 'ToLower', 'ToUpperInvariant', 'ToLowerInvariant', 'Trim',
  'TrimStart', 'TrimEnd', 'Split', 'Replace', 'Substring', 'Contains', 'StartsWith', 'EndsWith', 'IndexOf',
  'LastIndexOf', 'PadLeft', 'PadRight', 'Join', 'Format', 'GetType', 'Equals', 'CompareTo', 'ToCharArray',
  'IsNullOrEmpty', 'IsNullOrWhiteSpace', 'ReadAllText', 'ReadAllLines', 'Exists', 'GetFileName',
  'GetFileNameWithoutExtension', 'GetExtension', 'GetDirectoryName', 'Combine', 'GetFullPath', 'Round', 'Floor',
  'Ceiling', 'Abs', 'Max', 'Min', 'GetEnvironmentVariable', 'Where', 'ForEach'];
/** git에서 읽기 전용으로 보는 하위 명령. */
const GIT_READ_ONLY = ['status', 'log', 'diff', 'show', 'rev-parse', 'ls-files', 'blame', 'describe', 'shortlog'];

const psList = (xs) => xs.map((x) => `'${x.toLowerCase()}'`).join(',');

/** 검사할 명령은 환경 변수 PA_CHECK_COMMAND로 받는다. Windows PowerShell 5.1에서도 돌아야 한다. */
export const PS_CHECK_SCRIPT = String.raw`
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$ErrorActionPreference = 'Stop'
$src = [Environment]::GetEnvironmentVariable('PA_CHECK_COMMAND')
$tokens = $null; $parseErrors = $null
$ast = [System.Management.Automation.Language.Parser]::ParseInput($src, [ref]$tokens, [ref]$parseErrors)
$errs = @(); $unknown = @(); $note = $null
foreach ($e in $parseErrors) { $errs += [ordered]@{ line = $e.Extent.StartLineNumber; column = $e.Extent.StartColumnNumber; message = $e.Message } }
$readOnly = ($errs.Count -eq 0)
if ($errs.Count -eq 0) {
  try {
    $allow = @{}; foreach ($n in @(${psList(PS_READ_ONLY)})) { $allow[$n] = $true }
    $safe = @{}; foreach ($n in @(${psList(PS_SAFE_METHODS)})) { $safe[$n] = $true }
    $gitRead = @{}; foreach ($n in @(${psList(GIT_READ_ONLY)})) { $gitRead[$n] = $true }
    $defined = @{}
    foreach ($f in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.FunctionDefinitionAst] }, $true)) { $defined[$f.Name.ToLowerInvariant()] = $true }
    foreach ($c in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.CommandAst] }, $true)) {
      $name = $c.GetCommandName()
      if (-not $name) { $readOnly = $false; continue }
      if ($defined.ContainsKey($name.ToLowerInvariant()) -or $name -match '[*?\[]') { $readOnly = $false; continue }
      $found = Get-Command -Name $name -ErrorAction SilentlyContinue | Select-Object -First 1
      if (-not $found) {
        $readOnly = $false
        $isPath = $name -match '[\\/]'
        if (-not ($isPath -and (Test-Path -LiteralPath $name -ErrorAction SilentlyContinue))) { $unknown += $name }
        continue
      }
      $resolved = [string]$found.Name
      if ([string]$found.CommandType -eq 'Alias') { $resolved = [string]$found.ResolvedCommandName }
      if ([string]$found.CommandType -eq 'Application') {
        $app = [System.IO.Path]::GetFileNameWithoutExtension($resolved).ToLowerInvariant()
        $els = $c.CommandElements
        $sub = if ($els.Count -gt 1 -and $els[1] -is [System.Management.Automation.Language.StringConstantExpressionAst]) { $els[1].Value.ToLowerInvariant() } else { '' }
        $risky = @($els | Where-Object { $_.Extent.Text -match '--(output|ext-diff|textconv)' }).Count -gt 0
        if (-not ($app -eq 'git' -and $gitRead.ContainsKey($sub) -and -not $risky)) { $readOnly = $false }
        continue
      }
      if (-not $allow.ContainsKey($resolved.ToLowerInvariant())) { $readOnly = $false }
    }
    foreach ($m in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.InvokeMemberExpressionAst] }, $true)) {
      if (-not ($m.Member -is [System.Management.Automation.Language.StringConstantExpressionAst]) -or -not $safe.ContainsKey($m.Member.Value.ToLowerInvariant())) { $readOnly = $false }
    }
    foreach ($r in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.FileRedirectionAst] }, $true)) {
      if ($r.Location.Extent.Text -ne '$null') { $readOnly = $false }
    }
    foreach ($a in $ast.FindAll({ param($n) $n -is [System.Management.Automation.Language.AssignmentStatementAst] }, $true)) {
      $v = $a.Left
      if ($v -is [System.Management.Automation.Language.ConvertExpressionAst]) { $v = $v.Child }
      if (-not ($v -is [System.Management.Automation.Language.VariableExpressionAst])) { $readOnly = $false; continue }
      $p = $v.VariablePath
      if ($p.IsDriveQualified -and $p.DriveName -ne 'env' -and $p.DriveName -ne 'variable') { $readOnly = $false }
    }
  } catch {
    $readOnly = $false; $note = $_.Exception.Message
  }
}
[ordered]@{ errors = $errs; unknown = $unknown; read_only = $readOnly; note = $note } | ConvertTo-Json -Compress -Depth 4
`;

const asArray = (v) => (v === undefined || v === null ? [] : Array.isArray(v) ? v : [v]);

function checkEnv(shell, command) {
  const env = { ...process.env, PA_CHECK_COMMAND: command };
  delete env.PA_TOKEN;
  return shellEnv(shell, env);
}

function runPowerShellCheck(shell, command, root) {
  return new Promise((resolve) => {
    let child;
    try {
      // 여러 줄 스크립트를 명령줄 따옴표 처리와 무관하게 넘기려고 -EncodedCommand(UTF-16LE base64)를 쓴다
      const encoded = Buffer.from(PS_CHECK_SCRIPT, 'utf16le').toString('base64');
      child = spawn(shell.cmd, ['-NoLogo', '-NoProfile', '-NonInteractive', '-EncodedCommand', encoded], {
        cwd: root, env: checkEnv(shell, command), windowsHide: true,
        stdio: ['ignore', 'pipe', 'pipe'],
      });
    } catch (e) {
      resolve({ failed: e.message });
      return;
    }
    let out = '';
    let err = '';
    const timer = setTimeout(() => child.kill(), SHELL_CHECK_TIMEOUT_MS);
    child.stdout.on('data', (c) => { out += c; });
    child.stderr.on('data', (c) => { err += c; });
    child.on('error', (e) => {
      clearTimeout(timer);
      resolve({ failed: e.message });
    });
    child.on('close', () => {
      clearTimeout(timer);
      const line = out.trim().split('\n').pop() ?? '';
      try {
        resolve({ parsed: JSON.parse(line) });
      } catch {
        resolve({ failed: (err.trim() || out.trim() || '결과 없음').slice(0, 300) });
      }
    });
  });
}

async function checkPowerShell(shell, command, root) {
  const r = await runPowerShellCheck(shell, command, root);
  if (r.failed !== undefined) {
    return { warnings: [`PowerShell 구문 검사를 하지 못했습니다: ${r.failed}`], read_only: false };
  }
  const errors = asArray(r.parsed.errors);
  if (errors.length > 0) {
    const detail = errors.slice(0, 3).map((e) => `${e.message} (줄 ${e.line}, 열 ${e.column})`).join('; ');
    throw new ToolError('SYNTAX_ERROR', `PowerShell 구문 오류라 실행할 수 없습니다: ${detail}`);
  }
  const warnings = [];
  const unknown = asArray(r.parsed.unknown);
  if (unknown.length > 0) {
    warnings.push(`PowerShell에서 찾을 수 없는 명령: ${[...new Set(unknown)].slice(0, 5).join(', ')} `
      + '(cmdlet 이름이 틀렸거나 설치되지 않음)');
  }
  if (r.parsed.note) warnings.push(`읽기 전용 판정 중 오류: ${String(r.parsed.note).slice(0, 200)}`);
  return { warnings, read_only: r.parsed.read_only === true };
}

// ---- POSIX 셸: 구문(sh -n), 없는 명령(command -v), 읽기 전용 여부(허용 목록) ----

const POSIX_SYNTAX_SHELLS = new Set(['sh', 'bash', 'zsh', 'dash', 'ksh']);
const POSIX_READ_ONLY = new Set(['ls', 'cat', 'head', 'tail', 'wc', 'grep', 'egrep', 'fgrep', 'rg', 'pwd', 'echo',
  'printf', 'stat', 'du', 'df', 'which', 'whoami', 'uname', 'sort', 'cut', 'tr', 'basename', 'dirname', 'realpath',
  'readlink', 'diff', 'cmp', 'md5sum', 'sha1sum', 'sha256sum', 'shasum', 'md5', 'jq', 'column', 'nl', 'find', 'git',
  'true', 'id', 'ps', 'uptime', 'printenv']);
const POSIX_BUILTINS = new Set(['cd', 'echo', 'printf', 'test', '[', 'true', 'false', 'pwd', 'export', 'set',
  'unset', 'type', 'command', 'read', 'source', '.', 'exit', 'return', 'shift', 'alias', 'eval', 'exec', 'ulimit',
  'umask', 'wait', 'trap', 'local', 'declare', 'typeset', 'let', 'builtin', 'hash', 'jobs', 'kill', 'times']);
const FIND_WRITES = new Set(['-delete', '-exec', '-execdir', '-ok', '-okdir', '-fprint', '-fprint0', '-fprintf', '-fls']);

/**
 * 따옴표를 고려해 파이프(|)로 나눈 단어 목록. 판정할 수 없는 문법(; & > < $( ` 등)이 있으면 null.
 */
export function splitPosix(command) {
  const segments = [[]];
  let word = null;
  const endWord = () => {
    if (word !== null) segments[segments.length - 1].push(word);
    word = null;
  };
  for (let i = 0; i < command.length; i++) {
    const ch = command[i];
    if (ch === "'") {
      const close = command.indexOf("'", i + 1);
      if (close < 0) return null;
      word = (word ?? '') + command.slice(i + 1, close);
      i = close;
    } else if (ch === '"') {
      let j = i + 1;
      let text = '';
      for (; j < command.length && command[j] !== '"'; j++) {
        if (command[j] === '`' || (command[j] === '$' && command[j + 1] === '(')) return null;
        if (command[j] === '\\' && j + 1 < command.length) j++;
        text += command[j];
      }
      if (j >= command.length) return null;
      word = (word ?? '') + text;
      i = j;
    } else if (ch === '\\') {
      if (i + 1 >= command.length || command[i + 1] === '\n') return null;
      word = (word ?? '') + command[++i];
    } else if (ch === ' ' || ch === '\t') {
      endWord();
    } else if (ch === '|') {
      if (command[i + 1] === '|' || command[i + 1] === '&') return null;
      endWord();
      segments.push([]);
    } else if (';&<>()`{}#\n\r'.includes(ch) || (ch === '$' && command[i + 1] === '(')) {
      return null;
    } else {
      word = (word ?? '') + ch;
    }
  }
  endWord();
  return segments.some((s) => s.length === 0) ? null : segments;
}

/** 허용 목록의 읽기 명령만 파이프로 이은 명령인지 (판정할 수 없으면 false). */
export function posixReadOnly(command) {
  const segments = splitPosix(command);
  if (!segments) return false;
  return segments.every(([cmd, ...rest]) => {
    if (!POSIX_READ_ONLY.has(cmd) || cmd.includes('=')) return false;
    switch (cmd) {
      case 'find': return !rest.some((a) => FIND_WRITES.has(a));
      case 'git': return GIT_READ_ONLY.includes(rest[0]) && !rest.some((a) => /^--(output|ext-diff|textconv)/.test(a));
      case 'sort': return !rest.some((a) => /^-[a-zA-Z]*o/.test(a) || a.startsWith('--output') || a.startsWith('--compress'));
      case 'rg': return !rest.some((a) => a.startsWith('--pre'));
      default: return true;
    }
  });
}

function checkPosix(shell, command, root) {
  const warnings = [];
  // -n과 command -v "$1"은 sh 계열 문법이라 fish 등에서는 검사하지 않는다
  if (!POSIX_SYNTAX_SHELLS.has(shell.name)) return { warnings, read_only: posixReadOnly(command) };
  const r = spawnSync(shell.cmd, ['-n', '-c', command], { cwd: root, encoding: 'utf8', timeout: 5000 });
  if (r.error) {
    warnings.push(`구문 검사를 하지 못했습니다: ${r.error.message}`);
  } else if (r.status !== 0) {
    const detail = (r.stderr || r.stdout || '').trim().slice(0, 500) || `종료 코드 ${r.status}`;
    throw new ToolError('SYNTAX_ERROR', `${shell.name} 구문 오류라 실행할 수 없습니다: ${detail}`);
  }
  const segments = splitPosix(command);
  if (segments) {
    const missing = segments.map((s) => s[0])
      .filter((c) => !c.includes('/') && !c.includes('=') && !c.startsWith('$') && !POSIX_BUILTINS.has(c))
      .filter((c) => {
        // 찾지 못하면 0이 아닌 종료 코드 (bash 1, dash 127)
        const r = spawnSync(shell.cmd, ['-c', 'command -v "$1" >/dev/null 2>&1', 'check', c], { cwd: root, timeout: 5000 });
        return r.error === undefined && r.status !== null && r.status !== 0;
      });
    if (missing.length > 0) warnings.push(`찾을 수 없는 명령: ${[...new Set(missing)].join(', ')}`);
  }
  return { warnings, read_only: posixReadOnly(command) };
}
