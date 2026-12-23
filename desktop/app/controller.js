import path from 'node:path';
import { BridgeUi } from './bridge-ui.js';
import { AllowList } from './cli/allowlist.js';
import { Approver } from './cli/approval.js';
import { toWebSocketUrl } from './cli/config.js';
import { explain, probe } from './cli/connect.js';
import { resolveShell, workspaceKey } from './cli/platform.js';
import { relativeTime } from './cli/resume.js';
import { Session } from './cli/session.js';
import { loadSkills } from './cli/skills.js';
import { ToolRunner } from './cli/tools/index.js';
import { factLines, sanitize } from './cli/ui.js';

/** 왼쪽 대화 목록의 수. */
export const CHAT_LIMIT = 20;
/** 이어갈 때 보여 줄 앞의 메시지 수 (서버 최대). */
export const HISTORY_LIMIT = 50;

const DEFAULT_DEPS = { Session, ToolRunner, Approver, AllowList, resolveShell, workspaceKey, loadSkills, probe, explain };

/** probe 결과 안내. 앱은 pa login 대신 로그인 화면을 쓴다. */
export function explainForApp(r, explainFn = explain) {
  return explainFn(r).replace('"pa login"으로 ', '로그인 화면에 ');
}

/**
 * 창 하나 = 폴더 하나의 세션 (docs/design/desktop-app-design.md 2.1, 4.2). pa와 같은 Session·ToolRunner·Approver·AllowList를
 * 쓰고 화면 출력만 BridgeUi로 바꾼다. Electron을 쓰지 않아(창·IPC는 main.js) 가짜 Session으로 시험한다.
 * 대화 목록·이력 조회와 대화 바꾸기는 한 번에 하나씩 차례로 한다 (Session의 조회는 동시에 하나만 됨).
 */
export class Controller {
  #queue = Promise.resolve();

  /**
   * @param settings   { server, token, shell } (pa와 같은 config.json)
   * @param emit       화면 이벤트를 이 창의 렌더러로 보냄
   * @param onApproval 승인 카드를 띄울 때
   * @param deps       시험용으로 바꿀 것 (Session 등)
   */
  constructor({ root, settings, version, emit, onApproval, deps = {} }) {
    this.root = root;
    this.emit = emit;
    this.deps = { ...DEFAULT_DEPS, ...deps };
    this.ui = new BridgeUi({ emit, onApproval });
    this.key = this.deps.workspaceKey(root);
    const shell = this.deps.resolveShell(settings.shell);
    this.approver = new this.deps.Approver({ mode: 'ask', interactive: true, ui: this.ui,
      allowList: new this.deps.AllowList({ workspaceKey: this.key, root }) });
    this.session = new this.deps.Session({
      url: toWebSocketUrl(settings.server, settings.token),
      runner: new this.deps.ToolRunner({ root, shell }),
      approver: this.approver,
      ui: this.ui,
      // pa와 같은 cli 세션. 서버의 대화 목록에는 cli로 보이고 pa -c로 이어갈 수 있다
      client: { version, workspaceName: path.basename(root), os: process.platform, shell: shell.name,
        workspaceKey: this.key, skills: this.deps.loadSkills(root) },
      live: true,
    });
  }

  get workspace() {
    return path.basename(this.root);
  }

  get busy() {
    return this.session.busy;
  }

  state() {
    return { root: this.root, workspace: this.workspace, chatId: this.session.chatId, mode: this.approver.mode,
      busy: this.busy };
  }

  /** 연결하고 새 대화를 시작한다. 연결하지 못하면 원인(토큰·주소·Tailscale)을 알려 주는 오류. */
  async open() {
    await this.#connect(() => this.session.connect());
    await this.session.start(null);
    this.#chatChanged('open');
    const skills = this.session.client.skills;
    if (skills?.length) {
      this.ui.note(`프로젝트 스킬 ${skills.length}개를 엠마에게 알렸습니다 (${skills.map((s) => s.dir).join(', ')})`);
    }
    return this.state();
  }

  /**
   * 보내기. 작업 중이면 진행 중인 요청에 끼워 넣는다(서버가 지원할 때). 결과: {steered} 또는 {done, text}
   * 답은 reply 이벤트(실제 결과 줄 포함), 오류는 error, 중지·연결 끊김은 stopped 이벤트로도 알린다.
   */
  async send(text) {
    const message = String(text ?? '').trim();
    if (!message) return { done: 'empty', text: '' };
    if (this.session.busy) {
      const steered = this.session.steer(message);
      if (steered) this.ui.note(`↪ 진행 중인 작업에 전달: ${message}`);
      return { steered };
    }
    const result = await this.session.send(message);
    if (result.type === 'reply') {
      this.emit({ type: 'reply', text: sanitize(result.text), facts: factLines(result).map((l) => sanitize(l)) });
    } else if (result.type === 'error' && result.code === 'CANCELLED') {
      this.emit({ type: 'stopped', text: '중지했습니다' });
    } else if (result.type === 'error') {
      this.emit({ type: 'error', text: `[${result.code}] ${sanitize(result.message)}` });
    } else {
      this.emit({ type: 'stopped', text: '서버 연결이 끊겨 요청이 중단되었습니다. 다시 보내세요' });
    }
    this.refreshChats().catch(() => {});   // 제목·시각이 바뀜
    return { done: result.type, text: result.text ?? result.message ?? '' };
  }

  /** 진행 중인 요청 중지 (실행 중인 도구와 떠 있는 승인 카드도 멈춤). */
  cancel() {
    if (!this.session.busy) return false;
    this.ui.note('요청을 중지합니다…');
    this.session.cancel();
    return true;
  }

  answer(id, value) {
    return this.ui.answer(id, value);
  }

  setMode(mode) {
    this.approver.setMode(mode);
    return this.approver.mode;
  }

  /** 새 대화. 연결 하나에 대화 하나라 다시 연결한다. */
  newChat() {
    return this.#serial(async () => {
      this.#idle();
      await this.#connect(() => this.session.reopen(null));
      this.#chatChanged('new');
      await this.#listChats();
      return this.state();
    });
  }

  /** 대화 이어가기: 다시 연결하고 앞의 메시지(최근 50개)를 보여 준다. */
  resume(chatId) {
    return this.#serial(async () => {
      this.#idle();
      const id = Number(chatId);
      if (!Number.isInteger(id) || id <= 0) throw new Error('대화 번호가 올바르지 않습니다');
      try {
        await this.#connect(() => this.session.reopen(id));
      } catch (e) {
        if (e.restoredChatId) {
          this.#chatChanged('reconnect');
          throw new Error(`${e.message} (chat ${e.restoredChatId}에서 계속합니다)`);
        }
        throw e;
      }
      this.#chatChanged('resume');
      const messages = await this.session.history(HISTORY_LIMIT);
      this.emit({ type: 'history', messages: messages.map((m) => ({
        role: m.role === 'user' ? 'user' : 'assistant',
        text: sanitize(m.text ?? ''),
      })) });
      return this.state();
    });
  }

  /** 연결이 끊긴 뒤(재연결 5회 실패) 지금 대화로 다시 연결한다. */
  reconnect() {
    return this.#serial(async () => {
      await this.#connect(() => this.session.reopen(this.session.chatId ?? null));
      this.#chatChanged('reconnect');
      this.emit({ type: 'connection', connected: true });
      return this.state();
    });
  }

  /** 대화 목록: 이 폴더(기본), 모든 폴더(all), 찾기(query, 모든 폴더에서). chats 이벤트도 보낸다. */
  refreshChats(options = {}) {
    return this.#serial(() => this.#listChats(options));
  }

  close() {
    this.ui.cancelAll();
    this.session.close();
  }

  async #listChats({ all = false, query = '' } = {}) {
    const q = String(query ?? '').trim();
    const { items, hasMore } = await this.session.listChats(q || all
      ? { limit: CHAT_LIMIT, ...(q ? { query: q } : {}) }
      : { workspaceKey: this.key, limit: CHAT_LIMIT });
    const now = new Date();
    const chats = items.map((c) => ({
      chatId: c.chat_id,
      title: sanitize(c.title ?? ''),
      when: relativeTime(c.updated_at, now),
      type: c.client_type ?? '',
      workspace: sanitize(c.workspace_name ?? ''),
      running: Boolean(c.running),
    }));
    this.emit({ type: 'chats', scope: q ? 'search' : all ? 'all' : 'folder', query: q, chats, hasMore,
      current: this.session.chatId });
    return chats;
  }

  /** 연결. 실패하면 핸드셰이크를 직접 시도해 원인을 알려 준다 (pa의 connectOrExplain과 같음). */
  async #connect(fn) {
    try {
      return await fn();
    } catch (e) {
      if (e.code || e.restoredChatId) throw e;   // 서버가 답한 오류(없는 대화 등)
      const r = await this.deps.probe(this.session.url);
      throw new Error(r.ok ? (e.message || '서버에 연결할 수 없습니다') : explainForApp(r, this.deps.explain));
    }
  }

  #idle() {
    if (this.session.busy) throw new Error('작업 중에는 대화를 바꿀 수 없습니다. 먼저 중지하세요');
  }

  #chatChanged(reason) {
    this.emit({ type: 'chat', reason, ...this.state() });
  }

  #serial(fn) {
    const run = this.#queue.then(fn, fn);
    this.#queue = run.catch(() => {});
    return run;
  }
}
