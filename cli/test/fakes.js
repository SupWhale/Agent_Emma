/** 테스트용 UI: 출력은 기록하고, ask는 미리 정한 답을 순서대로 돌려준다. */
export function fakeUi(answers = []) {
  const log = [];
  const ui = {
    log,
    answers,
    asked: 0,
    async ask(question, timeoutMs, signal) {
      ui.asked++;
      log.push(['ask', question]);
      const a = answers.shift();
      if (typeof a === 'function') return a(signal);
      return a === undefined ? null : a;
    },
  };
  for (const m of ['status', 'draft', 'hostTask', 'hostBanner', 'toolStart', 'toolDone', 'toolFailed', 'activity', 'preview', 'note', 'print',
    'error', 'modeChanged', 'disconnected', 'notice', 'processExited']) {
    ui[m] = (...args) => log.push([m, ...args]);
  }
  return ui;
}

/** 테스트용 WebSocket: 서버 역할을 테스트 코드가 직접 한다. */
export class FakeWebSocket {
  static instances = [];

  constructor(url) {
    this.url = url;
    this.readyState = 0;
    this.sent = [];
    this.listeners = {};
    this.waiters = [];
    FakeWebSocket.instances.push(this);
    queueMicrotask(() => {
      this.readyState = 1;
      this.#emit('open', {});
    });
  }

  addEventListener(type, fn) {
    (this.listeners[type] ||= []).push(fn);
  }

  #emit(type, ev) {
    (this.listeners[type] || []).forEach((fn) => fn(ev));
  }

  send(data) {
    const msg = JSON.parse(data);
    this.sent.push(msg);
    const i = this.waiters.findIndex((w) => w.type === msg.type);
    if (i >= 0) this.waiters.splice(i, 1)[0].resolve(msg);
  }

  /** 클라이언트가 보낸 메시지 중 type이 일치하는 다음 메시지. */
  next(type) {
    const found = this.sent.find((m) => m.type === type && !m.seen);
    if (found) {
      found.seen = true;
      return Promise.resolve(found);
    }
    return new Promise((resolve) => this.waiters.push({ type, resolve: (m) => { m.seen = true; resolve(m); } }));
  }

  /** 서버 → 클라이언트 메시지. */
  push(obj) {
    this.#emit('message', { data: JSON.stringify(obj) });
  }

  close() {
    if (this.readyState === 3) return;
    this.readyState = 3;
    queueMicrotask(() => this.#emit('close', {}));
  }
}
