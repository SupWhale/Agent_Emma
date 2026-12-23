import { ToolError, invalid } from './errors.js';
import { ReadTracker, fileEdit, fileList, fileRead, fileWrite } from './files.js';
import { createPathResolver } from './paths.js';
import { headTail } from './limit.js';
import { NOTE_RESERVE } from './readwindow.js';
import { ProcessTable } from './processes.js';
import { fileSearch } from './search.js';
import { shellExec } from './shell.js';

/** CLI가 지원하는 로컬 도구 (session.start에서 서버에 선언). */
export const LOCAL_TOOLS = ['file_list', 'file_read', 'file_write', 'file_edit', 'file_search', 'shell_exec', 'process'];

/** 서버 표시와 무관하게 CLI가 항상 승인을 받는 도구. */
export const DANGEROUS_TOOLS = new Set(['file_write', 'file_edit', 'shell_exec']);

/** 읽기 전용 작업 호스트(pa host --read-only)가 제공하는 도구. 셸이 없으니 process도 없다. */
export const READ_ONLY_TOOLS = LOCAL_TOOLS.filter((t) => !DANGEROUS_TOOLS.has(t) && t !== 'process');

/** 결과가 최대 길이를 넘으면 앞 1/3과 뒤 2/3만 남긴다 (끝에 나오는 오류·완료 줄이 남게). */
export function truncate(text, maxChars) {
  return headTail(text, maxChars);
}

/** 인자 JSON 파싱. 비어 있으면 빈 객체, 객체가 아니면 INVALID_ARGUMENTS. */
export function parseArgs(json) {
  if (json === undefined || json === null || json.trim() === '') return {};
  let v;
  try {
    v = JSON.parse(json);
  } catch {
    throw invalid('인자 JSON을 해석할 수 없습니다');
  }
  if (v === null || typeof v !== 'object' || Array.isArray(v)) throw invalid('인자는 JSON 객체여야 합니다');
  return v;
}

/** 로컬 도구 실행기. reads: 이 세션에서 엠마가 내용을 아는 파일 (덮어쓰기 확인). */
export class ToolRunner {
  constructor({ root, shell, maxOutputChars = 8000 }) {
    this.paths = createPathResolver(root);
    this.shell = shell;
    this.maxOutputChars = maxOutputChars;
    this.reads = new ReadTracker();
    // shell_exec의 yield_sec로 넘긴 백그라운드 명령 (끝 알림은 세션이 onExit로 받음)
    this.processes = new ProcessTable();
  }

  get root() {
    return this.paths.root;
  }

  /**
   * 도구 실행. 성공 시 결과 문자열(최대 길이로 자름), 실패 시 ToolError를 던진다.
   * 예상하지 못한 예외는 FAILED로 바꾼다.
   */
  async run(name, args, { signal, timeoutMs, chatId } = {}) {
    try {
      const result = await this.#dispatch(name, args, { signal, timeoutMs, chatId });
      return truncate(result, this.maxOutputChars);
    } catch (e) {
      if (e instanceof ToolError) throw e;
      throw new ToolError('FAILED', String(e?.message ?? e));
    }
  }

  async #dispatch(name, args, { signal, timeoutMs, chatId }) {
    switch (name) {
      case 'file_list': return fileList(this.paths, args);
      case 'file_read':
        return fileRead(this.paths, args,
          { budget: Math.max(1, this.maxOutputChars - NOTE_RESERVE), reads: this.reads });
      case 'file_write': return fileWrite(this.paths, args, { reads: this.reads });
      case 'file_edit': return fileEdit(this.paths, args, { reads: this.reads });
      case 'file_search': return fileSearch(this.paths, args, { signal });
      case 'shell_exec':
        return shellExec({ root: this.paths.root, shell: this.shell, maxOutputChars: this.maxOutputChars,
          processes: this.processes }, args, { signal, timeoutMs, chatId });
      case 'process': return this.processes.run(args, { signal });
      default:
        throw new ToolError('UNKNOWN_TOOL', `지원하지 않는 도구입니다: ${name}`);
    }
  }
}
