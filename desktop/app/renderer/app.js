// 창 화면 (docs/design/desktop-app-design.md 4.1·4.2). 메인 프로세스와는 preload의 window.emma로만 이야기한다.
// 글은 모두 textContent와 마크다운 DOM 노드로만 넣는다 (innerHTML 없음).
(function () {
  'use strict';

  const $ = (id) => document.getElementById(id);
  const api = window.emma;
  const md = window.EmmaMarkdown;
  const STATUS_TEXT = { THINKING: '생각 중', TOOL_RUNNING: '도구 실행 중', WORKER_RUNNING: '하위 에이전트 실행 중',
    WAITING_APPROVAL: '승인 대기 중' };
  const OUTCOME = { y: '승인함', n: '거절함', w: '이 폴더에서 항상 승인하도록 넣고 승인함', a: '자동 허가로 바꾸고 승인함',
    timeout: '승인 대기 시간이 지나 거절됨', cancelled: '작업이 멈춰 닫힘' };
  /** 만들어지는 답을 다시 그리는 최소 간격. */
  const DRAFT_RENDER_MS = 100;

  const state = { screen: null, version: '', configured: false, server: '', folder: null, chatId: null, mode: 'ask',
    busy: false, connected: true, status: '', scope: 'folder' };

  let draft = null;           // 만들어지는 답 { id, box, body, text, timer }. draft id가 바뀌면 앞의 것은 버린다(서버 규약)
  let currentTool = null;     // 결과를 기다리는 도구 줄
  let lastPreview = null;     // 아직 승인 카드가 되지 않은 미리보기 { el, lines }
  const cards = new Map();    // 승인 id → { el, actions, interval, canKeep }

  // ---------- 도움 함수 ----------

  function el(tag, cls, text) {
    const node = document.createElement(tag);
    if (cls) node.className = cls;
    if (text !== undefined) node.textContent = text;
    return node;
  }

  function baseName(folder) {
    return String(folder).split(/[\\/]/).filter(Boolean).pop() || String(folder);
  }

  function show(screen) {
    for (const id of ['login', 'start', 'workspace']) $(id).hidden = id !== screen;
    state.screen = screen;
    document.body.dataset.ready = screen;
    statusLine();
  }

  function statusLine() {
    const parts = [];
    if (state.screen === 'workspace') parts.push(state.connected ? '연결됨' : '연결 끊김');
    if (state.busy) parts.push(state.status || '처리 중');
    if (state.version) parts.push(state.version);
    $('status-left').textContent = parts.join(' · ');
  }

  /** 메시지 화면 끝에 붙인다. 아래쪽을 보고 있었으면 따라 내려간다. */
  function addNode(node) {
    const m = $('messages');
    const near = m.scrollHeight - m.scrollTop - m.clientHeight < 160;
    m.append(node);
    if (near) m.scrollTop = m.scrollHeight;
    return node;
  }

  const addNote = (text, cls = '') => addNode(el('div', `note ${cls}`.trim(), text));
  const addError = (text) => addNode(el('div', 'error', text));
  const addDivider = (text) => addNode(el('div', 'divider', text));

  function clearMessages() {
    for (const card of cards.values()) clearInterval(card.interval);
    cards.clear();
    if (draft) clearTimeout(draft.timer);
    draft = null;
    currentTool = null;
    lastPreview = null;
    $('messages').replaceChildren();
  }

  function renderMarkdown(container, text) {
    container.replaceChildren(md.render(md.parse(text), document, {
      onLink: (href) => api.openLink(href).catch(() => {}),
      onCopy: (code) => api.copy(code).catch(() => {}),
    }));
  }

  function bubble(role, cls = '') {
    const box = el('div', `msg ${role} ${cls}`.trim());
    box.append(el('div', 'who', role === 'user' ? '나' : '엠마'));
    const body = el('div', 'body');
    box.append(body);
    addNode(box);
    return { box, body };
  }

  function addUser(text) {
    const { body } = bubble('user');
    body.textContent = text;
  }

  function linesBox(lines) {
    const box = el('div', 'lines');
    for (const line of lines) {
      const cls = line.startsWith('+ ') ? 'add' : line.startsWith('- ') ? 'del' : line.startsWith('⚠') ? 'warn' : '';
      box.append(el('div', cls, line || ' '));
    }
    return box;
  }

  // ---------- 답·도구·승인 ----------

  /** 만들던 답을 지금 그리고 커서를 뗀다 (요청이 끝나거나 도구가 시작될 때). */
  function flushDraft() {
    if (!draft) return;
    if (draft.timer) {
      clearTimeout(draft.timer);
      draft.timer = null;
      renderMarkdown(draft.body, draft.text);
    }
    draft.box.classList.remove('draft');
  }

  function onDraft(ev) {
    if (!draft || draft.id !== ev.id) {
      // 다음 모델 호출의 답: 앞의 임시 답은 버린다 (도구 줄·승인 카드는 남음)
      if (draft) {
        clearTimeout(draft.timer);
        draft.box.remove();
      }
      draft = { id: ev.id, ...bubble('assistant', 'draft'), text: '', timer: null };
    }
    draft.text += ev.text;
    const d = draft;
    if (!d.timer) {
      d.timer = setTimeout(() => {
        d.timer = null;
        renderMarkdown(d.body, d.text);
        const m = $('messages');
        if (m.scrollHeight - m.scrollTop - m.clientHeight < 200) m.scrollTop = m.scrollHeight;
      }, DRAFT_RENDER_MS);
    }
  }

  /** 답 확정: 만들던 답과 같으면 그 말풍선을, 다르면(되묻기 등으로 바뀜) 임시 답을 지우고 새 말풍선을 쓴다. */
  function onReply(ev) {
    flushDraft();
    let target;
    if (draft && draft.text.trim() === ev.text.trim()) {
      target = draft;
    } else {
      draft?.box.remove();
      target = bubble('assistant');
    }
    renderMarkdown(target.body, ev.text);
    if (ev.facts?.length) {
      // 모델의 답과 무관하게 서버가 기록한 실제 결과. 답과 다르면 이쪽이 사실
      const facts = el('div', 'facts');
      for (const line of ev.facts) facts.append(el('div', line.startsWith('⚠') ? 'warn' : '', line));
      target.box.append(facts);
    }
    draft = null;
    currentTool = null;
    lastPreview = null;
    $('messages').scrollTop = $('messages').scrollHeight;
  }

  function toolLine(ev, running) {
    const wrap = el('div');
    const line = el('div', `tool ${running ? 'running' : ''}`.trim());
    const result = el('span', 'result', ev.phase === 'server' ? ' · 서버에서 실행' : '');
    line.append(el('span', '', '▸ '), el('span', 'name', ev.name), el('span', '', ev.summary ? ` ${ev.summary}` : ''), result);
    const detail = el('div', 'detail', ev.detail || '');
    detail.hidden = true;
    line.addEventListener('click', () => {
      detail.hidden = !detail.hidden;
    });
    wrap.append(line, detail);
    addNode(wrap);
    return { line, result, detail };
  }

  function onTool(ev) {
    flushDraft();
    if (ev.phase === 'start') {
      currentTool = toolLine(ev, true);
    } else if (ev.phase === 'server') {
      toolLine(ev, false);
    } else {
      const t = currentTool ?? toolLine({ name: ev.name, summary: '' }, false);
      t.line.classList.remove('running');
      if (ev.phase === 'failed') t.line.classList.add('failed');
      t.result.textContent = ` · ${ev.summary}`;
      if (ev.detail) t.detail.textContent = `${t.detail.textContent ? `${t.detail.textContent}\n\n── 결과 ──\n` : ''}${ev.detail}`;
      currentTool = null;
    }
  }

  /** 미리보기는 접힌 줄로 둔다. 승인을 물으면 그 내용이 승인 카드가 된다 (자동 허가·항상 허용이면 접힌 줄로 남음). */
  function onPreview(ev) {
    const details = el('details', 'preview');
    details.append(el('summary', '', `미리보기 · ${ev.lines[0] ?? ''}`), linesBox(ev.lines));
    addNode(details);
    lastPreview = { el: details, lines: ev.lines };
  }

  function answer(id, value) {
    api.answer(id, value).catch((e) => addError(e.message));
  }

  function onApproval(ev) {
    const card = el('div', 'card');
    card.tabIndex = -1;
    card.append(el('div', 'card-title', '승인할까요?'));
    if (lastPreview) {
      lastPreview.el.remove();
      card.append(linesBox(lastPreview.lines));
      lastPreview = null;
    }
    const actions = el('div', 'actions');
    const choices = [['y', '승인 (Y)', 'primary'], ['n', '거절 (N)', '']];
    if (ev.canKeep) choices.push(['w', '이 폴더에서 항상 승인 (W)', '']);
    choices.push(['a', '자동 허가 (A)', '']);
    for (const [value, label, cls] of choices) {
      const b = el('button', cls, label);
      b.addEventListener('click', () => answer(ev.id, value));
      actions.append(b);
    }
    const timer = el('span', 'timer');
    actions.append(timer);
    card.append(actions);
    addNode(card);
    const deadline = ev.timeoutMs ? Date.now() + ev.timeoutMs : null;
    const tick = () => {
      if (!deadline) return;
      const s = Math.max(0, Math.round((deadline - Date.now()) / 1000));
      timer.textContent = `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')} 남음`;
    };
    tick();
    cards.set(ev.id, { el: card, actions, interval: setInterval(tick, 1000), canKeep: ev.canKeep });
    if (document.activeElement === $('input')) $('input').blur();
    card.focus();
    $('messages').scrollTop = $('messages').scrollHeight;
  }

  function onApprovalDone(ev) {
    const card = cards.get(ev.id);
    if (!card) return;
    clearInterval(card.interval);
    card.actions.remove();
    card.el.classList.add('done');
    card.el.append(el('div', 'outcome', OUTCOME[ev.result] ?? String(ev.result)));
    cards.delete(ev.id);
    if (!cards.size && state.screen === 'workspace') $('input').focus();
  }

  // ---------- 대화 ----------

  function setModeUi(mode) {
    state.mode = mode;
    for (const b of document.querySelectorAll('#mode button')) {
      const on = b.dataset.mode === mode;
      b.classList.toggle('active', on);
      b.setAttribute('aria-checked', String(on));
    }
  }

  function setMode(mode) {
    if (mode === state.mode) return;
    api.setMode(mode).catch((e) => addError(e.message));
  }

  function setBusy(busy) {
    state.busy = busy;
    const b = $('send');
    b.textContent = busy ? '중지' : '보내기';
    b.classList.toggle('stop', busy);
    b.classList.toggle('primary', !busy);
    if (!busy) state.status = '';
    statusLine();
  }

  function cancel() {
    if (state.busy) api.cancel().catch((e) => addError(e.message));
  }

  async function submit() {
    const input = $('input');
    const text = input.value;
    if (!text.trim()) return;
    if (state.busy) {
      // 작업 중 입력은 진행 중인 요청에 끼워 넣는다 (서버가 지원할 때)
      try {
        const r = await api.send(text);
        if (r?.steered) input.value = '';
        else addNote('작업이 끝나면 보낼 수 있습니다 (서버가 진행 중인 작업에 끼워 넣기를 받지 않음)');
      } catch (e) {
        addError(e.message);
      }
      return;
    }
    input.value = '';
    addUser(text.trim());
    setBusy(true);
    try {
      await api.send(text);
    } catch (e) {
      addError(e.message);
    } finally {
      flushDraft();
      setBusy(false);
    }
  }

  function enterWorkspace(folder) {
    state.folder = folder;
    state.chatId = folder.chatId;
    setModeUi(folder.mode);
    $('title').textContent = `chat ${folder.chatId} · ${folder.workspace}`;
    document.title = `${folder.workspace} — Emma`;
    show('workspace');
    $('input').focus();
  }

  function onChat(ev) {
    state.folder = { ...state.folder, ...ev };
    state.chatId = ev.chatId;
    setModeUi(ev.mode);
    $('title').textContent = `chat ${ev.chatId} · ${ev.workspace}`;
    document.title = `${ev.workspace} — Emma`;
    for (const li of $('chats').children) li.classList.toggle('active', Number(li.dataset.chatId) === ev.chatId);
    if (ev.reason === 'reconnect') {
      state.connected = true;
      $('band').hidden = true;
      addNote(`다시 연결했습니다 (chat ${ev.chatId})`);
    } else {
      clearMessages();
      if (ev.reason !== 'resume') addDivider(`chat ${ev.chatId} · ${ev.workspace} · 새 대화`);
    }
    statusLine();
  }

  function onHistory(ev) {
    if (!ev.messages.length) {
      addDivider(`chat ${state.chatId} · 메시지가 없는 대화`);
      return;
    }
    addDivider(`chat ${state.chatId} · 앞의 메시지 ${ev.messages.length}개`);
    for (const m of ev.messages) {
      if (m.role === 'user') {
        addUser(m.text);
      } else {
        const { body } = bubble('assistant');
        renderMarkdown(body, m.text);
      }
    }
    addDivider('── 여기서부터 이어집니다 ──');
    $('messages').scrollTop = $('messages').scrollHeight;
  }

  function renderChats(ev) {
    state.scope = ev.scope;
    $('chat-scope').textContent = ev.scope === 'search' ? `찾기: ${ev.query}` : ev.scope === 'all' ? '모든 폴더' : '이 폴더';
    $('scope-toggle').textContent = ev.scope === 'folder' ? '모든 폴더 보기' : '이 폴더만 보기';
    const list = $('chats');
    list.replaceChildren();
    if (!ev.chats.length) list.append(el('li', 'empty', ev.scope === 'search' ? '찾은 대화가 없습니다' : '대화가 없습니다'));
    for (const c of ev.chats) {
      const li = el('li');
      li.dataset.chatId = String(c.chatId);
      if (c.chatId === state.chatId) li.classList.add('active');
      const where = ev.scope !== 'folder' && c.workspace ? ` · ${c.workspace}` : ev.scope !== 'folder' && c.type ? ` · ${c.type}` : '';
      const head = el('div', 'head');
      head.append(el('span', c.running ? 'running' : '', `chat ${c.chatId}${where}`), el('span', '', c.when));
      li.append(head, el('div', 'chat-title', c.title || '(제목 없음)'));
      li.title = c.title;
      li.addEventListener('click', () => resume(c.chatId));
      list.append(li);
    }
  }

  function resume(chatId) {
    if (chatId === state.chatId) return;
    if (state.busy) {
      addNote('작업 중에는 대화를 바꿀 수 없습니다. 먼저 중지하세요');
      return;
    }
    api.resume(chatId).catch((e) => addError(e.message));
  }

  function listChats(options) {
    api.listChats(options).catch((e) => addError(e.message));
  }

  // ---------- 시작·로그인 ----------

  function startMessage(text) {
    $('start-message').textContent = text;
    $('start-message').hidden = !text;
  }

  function loginMessage(text, ok = false) {
    const m = $('login-message');
    m.textContent = text;
    m.classList.toggle('ok', ok);
    m.hidden = !text;
  }

  function renderStart(s) {
    $('start-server').textContent = s.server || '(설정 안 됨)';
    const list = $('recent');
    list.replaceChildren();
    if (!s.recent.length) list.append(el('li', 'empty', '아직 연 폴더가 없습니다'));
    for (const folder of s.recent) {
      const li = el('li');
      const open = el('button', 'open');
      open.title = folder;
      open.append(document.createTextNode(baseName(folder)), el('small', '', folder));
      open.addEventListener('click', () => openFolder(() => api.openRecent(folder)));
      const forget = el('button', 'forget', '×');
      forget.title = '목록에서 빼기';
      forget.addEventListener('click', async () => {
        try {
          renderStart({ ...s, recent: await api.forgetRecent(folder) });
        } catch (e) {
          startMessage(e.message);
        }
      });
      li.append(open, forget);
      list.append(li);
    }
  }

  async function openFolder(fn) {
    startMessage('');
    const buttons = document.querySelectorAll('#start button');
    buttons.forEach((b) => { b.disabled = true; });
    $('start-open').textContent = '연결 중…';
    try {
      const r = await fn();
      if (r?.folder && !r.newWindow && !r.focused) enterWorkspace(r.folder);
    } catch (e) {
      startMessage(e.message);
    } finally {
      buttons.forEach((b) => { b.disabled = false; });
      $('start-open').textContent = '폴더 열기…';
    }
  }

  function showLogin(canGoBack) {
    $('login-server').value = state.server;
    $('login-token').value = '';
    $('login-token-hint').textContent = state.configured ? '(비워 두면 저장된 토큰을 그대로 씁니다)' : '';
    $('login-back').hidden = !canGoBack;
    loginMessage('');
    show('login');
    $('login-server').focus();
  }

  async function backFromLogin() {
    const s = await api.state();
    applyState(s);
    if (s.folder) {
      show('workspace');
    } else {
      renderStart(s);
      show('start');
    }
  }

  async function saveLogin() {
    const save = $('login-save');
    save.disabled = true;
    loginMessage('연결을 확인하는 중…', true);
    try {
      await api.login($('login-server').value, $('login-token').value);
      await backFromLogin();
    } catch (e) {
      loginMessage(e.message);
    } finally {
      save.disabled = false;
    }
  }

  function showUpdate(update) {
    const right = $('status-right');
    right.replaceChildren(document.createTextNode(`새 버전 ${update.version}을 받았습니다 `));
    const b = el('button', '', '다시 시작');
    b.addEventListener('click', () => api.restart().catch(() => {}));
    right.append(b);
  }

  function applyState(s) {
    state.version = s.version;
    state.configured = s.configured;
    state.server = s.server;
    statusLine();
  }

  // ---------- 메인 프로세스의 화면 이벤트 ----------

  function onEvent(ev) {
    switch (ev.type) {
      case 'status':
        state.status = (STATUS_TEXT[ev.state] ?? ev.state) + (ev.detail ? `: ${ev.detail}` : '');
        statusLine();
        break;
      case 'draft': onDraft(ev); break;
      case 'reply': onReply(ev); break;
      case 'tool': onTool(ev); break;
      case 'preview': onPreview(ev); break;
      case 'approval': onApproval(ev); break;
      case 'approval-done': onApprovalDone(ev); break;
      case 'mode':
        setModeUi(ev.mode);
        addNote(ev.mode === 'auto' ? '승인: 자동 허가 — 위험한 작업도 묻지 않고 실행합니다' : '승인: 매번 묻기');
        break;
      case 'note': addNote(ev.text, ev.kind === 'process' ? (ev.ok ? 'process-ok' : 'process-fail') : ''); break;
      case 'stopped':
        flushDraft();
        addNote(ev.text);
        break;
      case 'error':
        if (state.screen === 'workspace') addError(ev.text);
        else if (state.screen === 'login') loginMessage(ev.text);
        else startMessage(ev.text);
        break;
      case 'connection':
        state.connected = ev.connected;
        $('band').hidden = ev.connected;
        statusLine();
        break;
      case 'chat': onChat(ev); break;
      case 'history': onHistory(ev); break;
      case 'chats': renderChats(ev); break;
      case 'folder': enterWorkspace(ev); break;
      case 'update': showUpdate(ev); break;
      case 'menu':
        if (ev.action === 'login') showLogin(state.configured);
        break;
      default:
        break;
    }
  }

  // ---------- 입력 ----------

  function bind() {
    $('send').addEventListener('click', () => (state.busy ? cancel() : submit()));
    $('input').addEventListener('keydown', (e) => {
      if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
        e.preventDefault();
        submit();
      }
    });
    document.addEventListener('keydown', (e) => {
      if (state.screen !== 'workspace') return;
      if (e.key === 'Tab' && e.shiftKey) {
        e.preventDefault();
        setMode(state.mode === 'ask' ? 'auto' : 'ask');
        return;
      }
      if (e.key === 'Escape' && state.busy) {
        e.preventDefault();
        cancel();
        return;
      }
      // 승인 카드: 글을 쓰는 칸 밖에서 Y·N·W·A
      const typing = ['INPUT', 'TEXTAREA'].includes(document.activeElement?.tagName);
      if (cards.size && !typing && !e.ctrlKey && !e.altKey && !e.metaKey) {
        const [id, card] = [...cards].pop();
        const key = e.key.toLowerCase();
        if (key === 'y' || key === 'n' || key === 'a' || (key === 'w' && card.canKeep)) {
          e.preventDefault();
          answer(id, key);
        }
      }
    });
    for (const b of document.querySelectorAll('#mode button')) b.addEventListener('click', () => setMode(b.dataset.mode));
    $('new-chat').addEventListener('click', () => {
      if (state.busy) {
        addNote('작업 중에는 새 대화를 시작할 수 없습니다. 먼저 중지하세요');
        return;
      }
      api.newChat().catch((e) => addError(e.message));
    });
    $('scope-toggle').addEventListener('click', () => {
      $('chat-search').value = '';
      listChats({ all: state.scope === 'folder' });
    });
    $('chat-search').addEventListener('keydown', (e) => {
      if (e.key !== 'Enter') return;
      const query = $('chat-search').value.trim();
      listChats(query ? { query } : {});
    });
    $('reconnect').addEventListener('click', () => {
      $('reconnect').disabled = true;
      api.reconnect().catch((e) => addError(e.message)).finally(() => { $('reconnect').disabled = false; });
    });
    $('start-open').addEventListener('click', () => openFolder(() => api.openFolder()));
    $('start-login').addEventListener('click', () => showLogin(true));
    $('login-save').addEventListener('click', saveLogin);
    $('login-token').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') saveLogin();
    });
    $('login-back').addEventListener('click', backFromLogin);
  }

  async function init() {
    if (!api || !md) {
      document.body.textContent = '앱을 불러오지 못했습니다 (preload 없음)';
      document.body.dataset.ready = 'error';
      return;
    }
    api.onEvent(onEvent);
    bind();
    const s = await api.state();
    applyState(s);
    if (s.folder) {
      enterWorkspace(s.folder);
      listChats({});
    } else if (!s.configured) {
      showLogin(false);
    } else {
      renderStart(s);
      show('start');
    }
    if (s.update) showUpdate(s.update);
  }

  init().catch((e) => {
    document.body.dataset.ready = 'error';
    document.body.textContent = `앱을 불러오지 못했습니다: ${e.message}`;
  });
})();
