import { buildPreview } from './approval.js';
import { checkTool } from './tools/check.js';
import { ToolError } from './tools/errors.js';
import { DANGEROUS_TOOLS, LOCAL_TOOLS, parseArgs } from './tools/index.js';
import { assessCommand, blockedMessage } from './tools/risk.js';

export const PROTOCOL = 2;
/** 작업 호스트가 서버에 알리는 선택 기능. tool.check: 승인 전에 위험 도구를 미리 확인(diff·경고·구문 검사). */
export const HOST_FEATURES = ['tool.check'];
/** 서버가 알리면 로컬 승인을 묻는 동안을 알린다 (승인 대기 시간을 제한 시간에서 빼기 위함). */
export const FEATURE_APPROVAL_STATE = 'tool.approval_state';
/** 서버가 진행 중인 요청에 chat.steer로 메시지를 끼워 넣을 수 있음 (loop-control-design.md 6장) */
export const FEATURE_STEER = 'chat.steer';
/** 서버가 백그라운드 명령의 끝 알림(process.exited)을 받음 (background-schedule-design.md 2.3) */
export const FEATURE_PROCESS_EXITED = 'process.exited';
const DEADLINE_MARGIN_MS = 500;

const NOT_EXECUTED = '실행하지 않았습니다(변경 없음). 같은 목적의 작업을 다른 인자나 도구로 다시 시도하지 말고, ';

/**
 * 승인되지 않은 작업의 결과 메시지. 모델이 실행된 것으로 오해하지 않도록 실행하지 않았음과 재시도 금지를 명시한다.
 */
export function rejectionMessage(reason) {
  switch (reason) {
    case 'non_interactive':
      return `비대화형 실행(pa -p)이라 사용자 승인을 받을 수 없어 ${NOT_EXECUTED}`
        + '이 작업에는 사용자 승인(대화형 실행 또는 --auto)이 필요하다고 알리세요';
    case 'timeout':
      return `승인 대기 시간이 지나 ${NOT_EXECUTED}승인이 필요했다고 사용자에게 그대로 알리세요`;
    default:
      return `사용자가 승인하지 않아 ${NOT_EXECUTED}승인이 필요했다고 사용자에게 그대로 알리세요`;
  }
}

/** 서버 오류 코드를 붙인 Error. */
function codedError(message, code) {
  return Object.assign(new Error(message), { code });
}

/** 도구 실행 중 난 예외를 tool.result·tool.check_result의 error로 보낼 ToolError로. */
function asToolError(e) {
  return e instanceof ToolError ? e : new ToolError('FAILED', String(e?.message ?? e));
}

/**
 * 서버와의 WebSocket 세션. 메시지 프로토콜, 로컬 도구 실행, 승인, 재연결을 담당한다.
 * 화면 출력은 ui 콜백으로만 한다.
 */
export class Session {
  /** live: 답변을 만들어지는 대로 받음 (chat.delta). 대화형 터미널에서만 켠다. */
  constructor({ url, runner, approver, ui, client, WebSocketImpl = globalThis.WebSocket,
    reconnect = { attempts: 5, delayMs: 3000 }, live = false }) {
    this.url = url;
    this.live = live;
    this.mode = 'chat';           // chat: 대화형 / host: 작업 호스트 (pa host)
    this.registration = null;     // 작업 호스트 등록 정보 (재연결 시 다시 등록)
    /** 작업 호스트가 끝나야 할 때(교체·이름 충돌) 풀리는 Promise. 결과는 끝난 이유 메시지. */
    this.stopped = new Promise((resolve) => { this.stopResolve = resolve; });
    this.runner = runner;
    this.approver = approver;
    this.ui = ui;
    this.client = client;
    this.WebSocketImpl = WebSocketImpl;
    this.reconnectPolicy = reconnect;
    this.ws = null;
    this.chatId = null;
    this.clientTools = [];
    this.features = [];           // 서버가 지원하는 선택 기능 (session.started.features, 예: chat.steer)
    this.pending = null;          // 진행 중인 chat.send의 resolve
    this.changedInRequest = false; // 마지막 chat.send 요청에서 파일을 쓰거나 고쳤거나 셸 명령을 실행했는지 (auto 모드 자동 이어하기의 진척)
    this.startWaiter = null;      // session.start 응답 대기
    this.requestWaiter = null;    // chat.list·chat.history 응답 대기 (한 번에 하나)
    this.executions = new Map();  // execution_id → AbortController
    this.closing = false;
    this.taskChatId = null;       // 작업 호스트: 지금 실행 중인 MCP 작업의 대화 (백그라운드 명령의 끝 알림을 남길 곳)
    if (runner?.processes) runner.processes.onExit = (info) => this.#processExited(info);
  }

  /** 연결. 핸드셰이크 실패(토큰 오류 등)면 reject. */
  connect() {
    return new Promise((resolve, reject) => {
      const ws = new this.WebSocketImpl(this.url);
      let opened = false;
      ws.addEventListener('open', () => {
        opened = true;
        this.ws = ws;
        resolve();
      });
      ws.addEventListener('message', (ev) => this.#onRaw(ev.data));
      ws.addEventListener('error', () => {
        if (!opened) reject(new Error('서버에 연결할 수 없습니다 (주소·토큰·Tailscale 연결 확인)'));
      });
      ws.addEventListener('close', () => {
        if (opened && this.ws === ws) this.#onClose();
      });
    });
  }

  /** 세션 시작. chatId가 있으면 이어가기. */
  start(chatId = null) {
    return new Promise((resolve, reject) => {
      this.startWaiter = { resolve, reject };
      this.#send({
        type: 'session.start',
        chat_id: chatId,
        client: {
          type: 'cli',
          version: this.client.version,
          protocol: PROTOCOL,
          tools: LOCAL_TOOLS,
          workspace: this.#workspace(),
          ...(this.live ? { features: ['chat.delta'] } : {}),
          ...this.#skills(),
        },
      });
    });
  }

  /**
   * 작업 호스트로 등록 (pa host). MCP 작업이 이 이름을 지정하면 서버가 이 연결로 도구 실행을 보낸다.
   * approval: caller(요청자가 승인한 위험 작업만 실행) / local(이 터미널에서 직접 승인). 결과: host.registered 메시지
   */
  register({ name, approval = 'caller', tools = LOCAL_TOOLS }) {
    this.mode = 'host';
    this.registration = { name, approval, tools };
    return new Promise((resolve, reject) => {
      this.startWaiter = { resolve, reject };
      this.#send({
        type: 'host.register',
        protocol: PROTOCOL,
        version: this.client.version,
        name,
        tools,
        workspace: this.#workspace(),
        approval,
        features: HOST_FEATURES,
        ...this.#skills(),
      });
    }).catch((e) => {
      // 이전 버전 서버는 모르는 type을 INVALID_MESSAGE("알 수 없는 type입니다: host.register")로 거절한다
      if (e.code === 'INVALID_MESSAGE' && String(e.message).includes('host.register')) {
        throw codedError('서버가 작업 호스트를 지원하지 않는 이전 버전입니다. 서버를 최신 버전으로 배포하세요', e.code);
      }
      throw e;
    });
  }

  /** 프로젝트 스킬 원문 (.agents/skills). 서버가 세션을 시작할 때 해석해 스킬 목록에 넣는다. */
  #skills() {
    return Array.isArray(this.client.skills) && this.client.skills.length ? { skills: this.client.skills } : {};
  }

  /** session.start·host.register의 workspace. */
  #workspace() {
    return { name: this.client.workspaceName, os: this.client.os, shell: this.client.shell,
      key: this.client.workspaceKey };
  }

  /** 작업 호스트를 끝낸다 (재연결하지 않음). */
  #stop(reason) {
    this.closing = true;
    this.stopResolve(reason);
  }

  /** 대화 목록. 세션 시작 전에도 가능. 결과: {items, hasMore} */
  /** query: 사용자·엠마 메시지에 이 낱말들이 모두 든 대화만. */
  async listChats({ clientType, workspaceKey, limit, offset, query } = {}) {
    const msg = await this.#request({ type: 'chat.list', client_type: clientType, workspace_key: workspaceKey,
      limit, offset, ...(query ? { query } : {}) }, 'chat.list.result');
    return { items: Array.isArray(msg.items) ? msg.items : [], hasMore: !!msg.has_more };
  }

  /** 현재 세션 대화의 최근 이력. 결과: [{role, text, created_at}] */
  async history(limit = 6) {
    const msg = await this.#request({ type: 'chat.history', limit }, 'chat.history.result');
    return Array.isArray(msg.messages) ? msg.messages : [];
  }

  #request(payload, responseType) {
    if (this.requestWaiter) return Promise.reject(new Error('이전 조회가 끝나지 않았습니다'));
    return new Promise((resolve, reject) => {
      this.requestWaiter = { responseType, resolve, reject };
      this.#send(payload);
    }).catch((e) => {
      // 이전 버전 서버는 모르는 type을 INVALID_MESSAGE("알 수 없는 type입니다: chat.list")로 거절한다
      if (e.code === 'INVALID_MESSAGE' && String(e.message).includes(payload.type)) {
        throw codedError('서버가 대화 목록·이어가기를 지원하지 않는 이전 버전입니다. 서버를 최신 버전으로 배포하세요', e.code);
      }
      throw e;
    });
  }

  /** 메시지 전송 후 결과: {type:'reply', text, …} | {type:'error', code, message} | {type:'interrupted'} */
  send(text) {
    if (this.pending) return Promise.resolve({ type: 'error', code: 'BUSY', message: '이전 요청을 처리 중입니다' });
    // 연결이 없으면(재연결 중 등) 보내지 못한 채 답을 기다리지 않도록 바로 알린다
    if (this.ws?.readyState !== 1) {
      return Promise.resolve({ type: 'error', code: 'DISCONNECTED',
        message: '서버에 연결되어 있지 않습니다. 잠시 후 다시 보내거나 /new로 다시 연결하세요' });
    }
    return new Promise((resolve) => {
      this.pending = resolve;
      this.changedInRequest = false;
      this.#send({ type: 'chat.send', text });
    });
  }

  get busy() {
    return this.pending !== null;
  }

  /** 진행 중인 요청에 메시지를 끼워 넣는다 (서버가 chat.steer를 지원할 때). 보냈으면 true. */
  steer(text) {
    if (!this.pending || !this.features.includes(FEATURE_STEER) || this.ws?.readyState !== 1) return false;
    this.#send({ type: 'chat.steer', text });
    return true;
  }

  /** 진행 중인 요청 취소 (Ctrl+C). 실행 중인 로컬 도구도 중단한다. */
  cancel() {
    this.#abortExecutions();
    if (this.pending) this.#send({ type: 'chat.cancel' });
  }

  close() {
    this.closing = true;
    this.#abortExecutions();
    this.runner?.processes?.closeAll();
    this.ws?.close();
  }

  /**
   * 새 연결로 세션을 다시 시작 (/new, /resume). 이전 연결의 종료는 재연결로 처리하지 않는다.
   * 시작하지 못하면(없는 대화 번호 등) 원래 대화로 다시 연결하고, 오류에 restoredChatId를 붙여 던진다.
   */
  async reopen(chatId) {
    const previous = this.chatId;
    try {
      return await this.#replaceConnection(chatId);
    } catch (e) {
      if (previous !== null && previous !== chatId) {
        try {
          await this.#replaceConnection(previous);
          e.restoredChatId = previous;
        } catch {
          // 원래 대화로도 돌아가지 못함: 처음 오류를 그대로 알린다
        }
      }
      throw e;
    }
  }

  async #replaceConnection(chatId) {
    this.#abortExecutions();
    const old = this.ws;
    this.ws = null;
    old?.close();
    await this.connect();
    return this.start(chatId);
  }

  #send(obj) {
    if (this.ws && this.ws.readyState === 1) this.ws.send(JSON.stringify(obj));
  }

  #finish(result) {
    const p = this.pending;
    this.pending = null;
    p?.(result);
  }

  #onRaw(data) {
    let msg;
    try {
      msg = JSON.parse(typeof data === 'string' ? data : data.toString());
    } catch {
      return;
    }
    switch (msg.type) {
      case 'session.started':
        this.chatId = msg.chat_id;
        this.clientTools = Array.isArray(msg.client_tools) ? msg.client_tools : [];
        this.features = Array.isArray(msg.features) ? msg.features : [];
        if (msg.limits?.max_output_chars) this.runner.maxOutputChars = msg.limits.max_output_chars;
        this.startWaiter?.resolve(msg);
        this.startWaiter = null;
        break;
      case 'host.registered':
        this.clientTools = Array.isArray(msg.tools) ? msg.tools : [];
        this.features = Array.isArray(msg.features) ? msg.features : [];
        if (msg.limits?.max_output_chars) this.runner.maxOutputChars = msg.limits.max_output_chars;
        this.startWaiter?.resolve(msg);
        this.startWaiter = null;
        break;
      case 'host.task':
        if (msg.event === 'started') this.taskChatId = msg.chat_id ?? null;
        this.ui.hostTask?.(msg);
        break;
      case 'chat.list.result':
      case 'chat.history.result':
        if (this.requestWaiter?.responseType === msg.type) {
          const w = this.requestWaiter;
          this.requestWaiter = null;
          w.resolve(msg);
        }
        break;
      case 'agent.status':
        this.ui.status(msg.state, msg.detail);
        break;
      case 'chat.delta':
        // 만들어지고 있는 답변. 최종 답변은 chat.reply
        if (this.pending && typeof msg.text === 'string') this.ui.draft?.(msg.draft_id, msg.text);
        break;
      case 'tool.execute':
        this.#execute(msg);
        break;
      case 'tool.check':
        this.#check(msg);
        break;
      case 'tool.cancel':
        this.executions.get(msg.execution_id)?.abort();
        break;
      case 'tool.activity':
        this.ui.activity(msg.tool_name, msg.arguments);
        break;
      case 'tool.approval_request':
        this.#serverApproval(msg);
        break;
      case 'chat.notice':
        // 요청 없이 생긴 알림. 요청의 끝(chat.reply)이 아니므로 기다리는 답에 섞지 않는다
        if (msg.chat_id === this.chatId) this.ui.notice?.(msg.text);
        break;
      case 'chat.reply':
        this.#finish({
          type: 'reply',
          text: msg.text,
          toolCount: Number(msg.tool_count) || 0,
          changes: Array.isArray(msg.changes) ? msg.changes : [],
          toolErrors: Array.isArray(msg.tool_errors) ? msg.tool_errors : [],
        });
        break;
      case 'error':
        if (this.startWaiter) {
          this.startWaiter.reject(codedError(msg.message, msg.code));
          this.startWaiter = null;
        } else if (msg.code === 'STEER_NOT_APPLIED') {
          // 끼워 넣지 못한 메시지: 진행 중인 요청의 끝이 아니므로 기다리는 답을 끝내지 않는다
          this.ui.error(`[${msg.code}] ${msg.message}`);
        } else if (this.requestWaiter) {
          const w = this.requestWaiter;
          this.requestWaiter = null;
          w.reject(codedError(msg.message, msg.code));
        } else if (this.pending) {
          this.#finish({ type: 'error', code: msg.code, message: msg.message });
        } else if (msg.code === 'CLIENT_REPLACED') {
          // 같은 폴더에서 다른 pa host가 시작됨: 서로 밀어내지 않도록 재연결하지 않고 끝낸다
          this.#stop('같은 폴더에서 다른 pa host가 시작되어 이 호스트를 끝냅니다');
        } else {
          this.ui.error(`[${msg.code}] ${msg.message}`);
        }
        break;
      default:
        break;
    }
  }

  /** tool.execute: 로컬 승인 후 실행하고 tool.result로 응답. */
  async #execute(msg) {
    const id = msg.execution_id;
    if (typeof id !== 'string' || this.executions.has(id)) return;
    const name = msg.tool_name;
    const ac = new AbortController();
    this.executions.set(id, ac);
    const deadline = Date.now() + Number(msg.timeout_sec || 0) * 1000 - DEADLINE_MARGIN_MS;
    const remaining = () => Math.max(1, deadline - Date.now());
    let args = {};
    try {
      if (!this.clientTools.includes(name)) {
        throw new ToolError('UNKNOWN_TOOL', `허용되지 않은 도구입니다: ${name}`);
      }
      args = parseArgs(msg.arguments);
      this.ui.toolStart(name, args);
      // 되돌릴 수 없는 명령은 승인 방식(ask·auto·항상 허용·요청자 승인)과 상관없이 실행하지 않는다
      const risk = name === 'shell_exec' ? this.#risk(args) : null;
      if (risk?.blocked) throw new ToolError('BLOCKED', blockedMessage(risk.blocked));
      if (msg.dangerous === true || DANGEROUS_TOOLS.has(name)) {
        const preview = [...buildPreview(name, args, this.runner), ...(risk?.warnings ?? []).map((w) => `⚠ ${w}`)];
        const allow = name === 'shell_exec' ? { tool: name, command: String(args.command ?? '') } : null;
        if (this.mode === 'host' && this.registration.approval === 'caller') {
          // 작업을 맡긴 에이전트가 서버에서 승인한 작업만 실행한다. 대화형 pa는 이 표시를 믿지 않는다
          if (msg.pre_approved !== true) {
            throw new ToolError('REJECTED', `요청자 승인 없이 온 위험 작업이라 ${NOT_EXECUTED}승인이 필요하다고 보고하세요`);
          }
          this.ui.preview(preview);
          // 서버는 이 PC의 항상 허용 목록(tool.check의 always_allowed)이면 요청자에게 묻지 않고 보낸다
          this.ui.note(this.approver?.isAlwaysAllowed(allow) ? '(항상 허용: 이 폴더)' : '(요청자 승인됨)');
        } else {
          const decision = await this.approver.approve({ preview, timeoutMs: remaining(), signal: ac.signal, allow,
            onAsk: (asking) => this.#approvalState(id, asking) });
          if (ac.signal.aborted) throw new ToolError('CANCELLED', '실행이 중단되었습니다');
          if (!decision.approved) throw new ToolError('REJECTED', rejectionMessage(decision.reason));
        }
      }
      const result = await this.runner.run(name, args, { signal: ac.signal, timeoutMs: remaining(),
        chatId: this.mode === 'host' ? this.taskChatId : this.chatId });
      this.ui.toolDone(name, args, result);
      if (DANGEROUS_TOOLS.has(name)) this.changedInRequest = true;
      this.#send({ type: 'tool.result', execution_id: id, result });
    } catch (e) {
      const err = asToolError(e);
      this.ui.toolFailed(name, err);
      this.#send({ type: 'tool.result', execution_id: id, error: { code: err.code, message: err.message } });
    } finally {
      this.executions.delete(id);
    }
  }

  /** 백그라운드 명령이 끝남: 화면에 한 줄, 서버가 받으면 그 대화에 알림으로 남긴다. */
  #processExited(info) {
    this.ui.processExited?.(info);
    if (info.chat_id !== null && this.features.includes(FEATURE_PROCESS_EXITED) && this.ws?.readyState === 1) {
      this.#send({ type: 'process.exited', ...info });
    }
  }

  /** shell_exec 명령의 위험 판정 (금지·경고). */
  #risk(args) {
    return assessCommand(String(args.command ?? ''), this.runner.shell?.kind ?? 'posix');
  }

  /** 로컬 승인을 묻는 중인지 서버에 알린다 (서버가 tool.approval_state를 지원할 때만). */
  #approvalState(executionId, asking) {
    if (this.features.includes(FEATURE_APPROVAL_STATE)) {
      this.#send({ type: 'tool.approval_state', execution_id: executionId, asking });
    }
  }

  /**
   * tool.check: 위험 도구를 실행하지 않고 미리 확인해 tool.check_result로 응답한다 (작업 호스트, 요청자 승인 전).
   * 실행해도 실패할 작업(금지 명령 포함)이면 error, 아니면 diff·경고·읽기 전용 여부,
   * 이 폴더에서 항상 허용한 명령이면 always_allowed.
   */
  async #check(msg) {
    const id = msg.check_id;
    if (typeof id !== 'string') return;
    try {
      if (!this.clientTools.includes(msg.tool_name)) {
        throw new ToolError('UNKNOWN_TOOL', `허용되지 않은 도구입니다: ${msg.tool_name}`);
      }
      const args = parseArgs(msg.arguments);
      const result = await checkTool(msg.tool_name, args, this.runner);
      if (msg.tool_name === 'shell_exec'
        && this.approver?.isAlwaysAllowed({ tool: 'shell_exec', command: String(args.command ?? '') })) {
        result.always_allowed = true;
      }
      this.#send({ type: 'tool.check_result', check_id: id, result });
    } catch (e) {
      const err = asToolError(e);
      this.ui.note(`(승인 전 확인 실패: ${msg.tool_name} [${err.code}] ${err.message})`);
      this.#send({ type: 'tool.check_result', check_id: id, error: { code: err.code, message: err.message } });
    }
  }

  /** 서버에서 실행되는 위험 도구(ssh_exec 등)의 승인. */
  async #serverApproval(msg) {
    let pretty = msg.arguments;
    try {
      pretty = JSON.stringify(JSON.parse(msg.arguments), null, 2);
    } catch {
      // 원본 그대로
    }
    const ac = new AbortController();
    const id = `approval:${msg.approval_id}`;
    this.executions.set(id, ac);
    const warnings = Array.isArray(msg.warnings) ? msg.warnings.filter((w) => typeof w === 'string') : [];
    try {
      const decision = await this.approver.approve({
        preview: [`${msg.tool_name} (서버에서 실행)`, ...String(pretty).split('\n'), ...warnings.map((w) => `⚠ ${w}`)],
        timeoutMs: Number(msg.timeout_sec || 60) * 1000,
        signal: ac.signal,
      });
      this.#send({ type: 'approval.response', approval_id: msg.approval_id,
        approved: decision.approved && !ac.signal.aborted });
    } finally {
      this.executions.delete(id);
    }
  }

  #abortExecutions() {
    for (const ac of this.executions.values()) ac.abort();
  }

  async #onClose() {
    this.ws = null;
    this.#abortExecutions();
    this.startWaiter?.reject(new Error('연결이 끊어졌습니다'));
    this.requestWaiter?.reject(new Error('연결이 끊어졌습니다'));
    this.requestWaiter = null;
    this.startWaiter = null;
    if (this.closing) return;
    if (this.pending) this.#finish({ type: 'interrupted' });
    this.ui.note('서버 연결이 끊어졌습니다. 재연결을 시도합니다…');
    for (let i = 1; i <= this.reconnectPolicy.attempts && !this.closing; i++) {
      await new Promise((r) => setTimeout(r, this.reconnectPolicy.delayMs));
      try {
        await this.connect();
        if (this.mode === 'host') {
          await this.register(this.registration);
          this.ui.note(`재연결되었습니다 (${this.registration.name})`);
        } else {
          await this.start(this.chatId);
          this.ui.note(`재연결되었습니다 (chat ${this.chatId})`);
        }
        return;
      } catch (e) {
        if (e?.code === 'CLIENT_NAME_TAKEN') {
          // 끊긴 사이에 다른 폴더가 같은 이름으로 연결함
          this.#stop(e.message);
          return;
        }
        const total = Number.isFinite(this.reconnectPolicy.attempts) ? `/${this.reconnectPolicy.attempts}` : '';
        this.ui.note(`재연결 실패 (${i}${total})`);
      }
    }
    if (!this.closing) this.ui.disconnected();
  }
}
