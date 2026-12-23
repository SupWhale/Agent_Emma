import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

/** 임시 폴더 (작업 폴더로 씀). */
export function tempDir(prefix = 'emma-desktop-') {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

/**
 * cli/src/session.js의 Session과 같은 모양의 가짜. 서버 없이 Controller를 시험한다.
 * replies: send가 차례로 돌려줄 결과 (함수면 불러서), 없으면 기본 답.
 */
export class FakeSession {
  static last = null;

  constructor(options) {
    this.options = options;
    this.url = options.url;
    this.client = options.client;
    this.ui = options.ui;
    this.chatId = null;
    this.pending = null;
    this.features = ['chat.steer'];
    this.calls = [];
    this.replies = [];
    this.connectError = null;
    this.reopenError = null;
    this.chats = [{ chat_id: 41, title: '테스트 실패 원인', updated_at: new Date().toISOString(), client_type: 'cli',
      workspace_name: 'proj', running: false }];
    this.messages = [{ role: 'user', text: '안녕' }, { role: 'assistant', text: '**네**' }];
    FakeSession.last = this;
  }

  get busy() {
    return this.pending !== null;
  }

  async connect() {
    this.calls.push(['connect']);
    if (this.connectError) throw this.connectError;
  }

  async start(chatId) {
    this.calls.push(['start', chatId]);
    this.chatId = chatId ?? 41;
    return { chat_id: this.chatId };
  }

  /** 답을 기다리는 동안 busy. release()로 끝낸다(기다리게 했으면). */
  send(text) {
    this.calls.push(['send', text]);
    const next = this.replies.shift();
    return new Promise((resolve) => {
      this.pending = resolve;
      if (next === 'hold') return;
      const r = typeof next === 'function' ? next() : next ?? { type: 'reply', text: '네', toolCount: 1,
        changes: [{ name: 'file_edit', target: 'calc.js' }], toolErrors: [] };
      this.release(r);
    });
  }

  release(result) {
    const p = this.pending;
    this.pending = null;
    p?.(result);
  }

  steer(text) {
    this.calls.push(['steer', text]);
    return this.busy && this.features.includes('chat.steer');
  }

  cancel() {
    this.calls.push(['cancel']);
    if (this.pending) this.release({ type: 'error', code: 'CANCELLED', message: '요청이 취소되었습니다' });
  }

  async reopen(chatId) {
    this.calls.push(['reopen', chatId]);
    if (this.reopenError) throw this.reopenError;
    this.chatId = chatId ?? 99;
    return { chat_id: this.chatId };
  }

  async history(limit) {
    this.calls.push(['history', limit]);
    return this.messages;
  }

  async listChats(options) {
    this.calls.push(['listChats', options]);
    return { items: this.chats, hasMore: false };
  }

  close() {
    this.calls.push(['close']);
  }
}
