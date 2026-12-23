import fs from 'node:fs';
import path from 'node:path';
import { configDir, isWindows } from './platform.js';
import { assessCommand } from './tools/risk.js';

/** 항상 허용 목록 파일 (config.json과 같은 폴더). */
export function allowListPath(env = process.env) {
  return path.join(configDir(env), 'approvals.json');
}

const valid = (r) => r && typeof r.workspace_key === 'string' && typeof r.tool === 'string'
  && typeof r.command === 'string';

/**
 * 이 PC의 "항상 허용" 명령 목록 (docs/design/approval-safety-design.md 4장).
 * 작업 폴더 키 + 도구 + 명령 글자 그대로(앞뒤 공백 무시)가 같을 때만 맞는다.
 * pa와 pa host가 같은 파일을 쓰므로 찾을 때마다 다시 읽는다.
 */
export class AllowList {
  constructor({ file = allowListPath(), workspaceKey, root, now = () => new Date() }) {
    this.file = file;
    this.workspaceKey = workspaceKey;
    this.root = root;
    this.now = now;
  }

  /** 파일의 규칙. 없으면 빈 목록, 읽을 수 없거나 형식이 틀리면 broken (덮어쓰지 않기 위함). */
  #read() {
    let raw;
    try {
      raw = fs.readFileSync(this.file, 'utf8');
    } catch (e) {
      return { rules: [], broken: e.code !== 'ENOENT' };
    }
    try {
      const data = JSON.parse(raw);
      if (Array.isArray(data?.rules)) return { rules: data.rules.filter(valid), broken: false };
    } catch {
      // 아래에서 broken
    }
    return { rules: [], broken: true };
  }

  #writable() {
    const { rules, broken } = this.#read();
    if (broken) throw new Error(`목록 파일을 읽을 수 없어 바꾸지 않았습니다 (${this.file})`);
    return rules;
  }

  #write(rules) {
    fs.mkdirSync(path.dirname(this.file), { recursive: true, mode: 0o700 });
    const tmp = `${this.file}.${process.pid}.tmp`;
    fs.writeFileSync(tmp, `${JSON.stringify({ version: 1, rules }, null, 2)}\n`, { mode: 0o600 });
    fs.renameSync(tmp, this.file);
    if (!isWindows) fs.chmodSync(this.file, 0o600);
  }

  #matches(rule, tool, command) {
    return rule.workspace_key === this.workspaceKey && rule.tool === tool && rule.command === command;
  }

  /** 이 폴더에서 항상 허용한 명령인지. */
  has(tool, command) {
    const c = String(command ?? '').trim();
    return c !== '' && this.#read().rules.some((r) => this.#matches(r, tool, c));
  }

  /** 이 폴더에 넣는다. 결과: { added } (이미 있으면 false). 파일을 읽거나 쓸 수 없으면 Error. */
  add(tool, command) {
    const c = String(command ?? '').trim();
    if (c === '') throw new Error('빈 명령은 넣을 수 없습니다');
    const rules = this.#writable();
    if (rules.some((r) => this.#matches(r, tool, c))) return { added: false };
    rules.push({ workspace_key: this.workspaceKey, root: this.root, tool, command: c, added_at: this.now().toISOString() });
    this.#write(rules);
    return { added: true };
  }

  /** 이 폴더의 규칙 (추가한 순서). */
  list() {
    return this.#read().rules.filter((r) => r.workspace_key === this.workspaceKey);
  }

  /** 모든 폴더의 규칙. */
  listAll() {
    return this.#read().rules;
  }

  /** 이 폴더 목록의 번호(1부터)를 뺀다. 결과: 뺀 규칙, 없는 번호면 null. */
  remove(number) {
    const rules = this.#writable();
    const mine = rules.filter((r) => r.workspace_key === this.workspaceKey);
    const target = mine[number - 1];
    if (!target) return null;
    this.#write(rules.filter((r) => r !== target));
    return target;
  }
}

const day = (iso) => String(iso ?? '').slice(0, 10);

/**
 * pa approvals: 목록·추가·삭제. out(줄)로 출력하고 종료 코드를 돌려준다.
 * action: null(목록) / add / remove, arg: 명령 또는 번호, all: 모든 폴더
 */
export function approvalsCommand({ action, arg, all }, { allowList, shellKind, out }) {
  if (action === 'add') {
    const risk = assessCommand(arg, shellKind);
    if (risk.blocked) {
      out(`넣지 않았습니다: 실행하지 않는 명령입니다(${risk.blocked})`);
      return 1;
    }
    const { added } = allowList.add('shell_exec', arg);
    out(added ? `이 폴더의 항상 허용 목록에 넣었습니다: ${arg.trim()}` : `이미 목록에 있습니다: ${arg.trim()}`);
    for (const w of risk.warnings) out(`  ⚠ ${w}`);
    return 0;
  }
  if (action === 'remove') {
    const n = Number(arg);
    const removed = Number.isInteger(n) && n >= 1 ? allowList.remove(n) : null;
    if (!removed) {
      out(`이 폴더 목록에 ${arg}번이 없습니다 (pa approvals로 번호 확인)`);
      return 1;
    }
    out(`뺐습니다: ${removed.command}`);
    return 0;
  }
  if (all) {
    const rules = allowList.listAll();
    if (!rules.length) {
      out('항상 허용한 명령이 없습니다.');
      return 0;
    }
    const byRoot = new Map();
    for (const r of rules) byRoot.set(r.root ?? r.workspace_key, [...(byRoot.get(r.root ?? r.workspace_key) ?? []), r]);
    for (const [root, list] of byRoot) {
      out(root);
      for (const r of list) out(`  - ${r.command}  (${day(r.added_at)})`);
    }
    return 0;
  }
  const mine = allowList.list();
  if (!mine.length) {
    out('이 폴더에서 항상 허용한 명령이 없습니다. 승인 질문의 [w] 또는 pa approvals add "<명령>"으로 넣습니다.');
    return 0;
  }
  mine.forEach((r, i) => out(`${String(i + 1).padStart(3)}. ${r.command}  (${day(r.added_at)})`));
  out('\n빼기: pa approvals remove <번호>');
  return 0;
}
