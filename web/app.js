'use strict';

// 서버에서 받은 텍스트는 textContent로만 렌더링한다 (innerHTML 사용 금지).
(() => {
  const $ = (id) => document.getElementById(id);
  const el = {
    connectForm: $('connect-form'), token: $('token'), connectBtn: $('connect-btn'), connState: $('conn-state'),
    newChatBtn: $('new-chat-btn'), listBtn: $('list-btn'), sessionInfo: $('session-info'),
    chatListPanel: $('chat-list-panel'), chatList: $('chat-list'),
    messages: $('messages'), status: $('status'),
    sendForm: $('send-form'), input: $('input'), sendBtn: $('send-btn'),
    approval: $('approval'), approvalTool: $('approval-tool'), approvalArgs: $('approval-args'),
    approvalWarnings: $('approval-warnings'),
    approvalRemaining: $('approval-remaining'), approveBtn: $('approve-btn'), rejectBtn: $('reject-btn'),
  };

  const STATUS_TEXT = {
    THINKING: '생각 중',
    TOOL_RUNNING: '도구 실행 중',
    WORKER_RUNNING: '하위 에이전트 실행 중',
    WAITING_APPROVAL: '승인 대기 중',
  };

  let ws = null;
  let token = null;          // 메모리에만 보관
  let sessionStarted = false;
  let waitingReply = false;
  let pendingApproval = null; // { id, timer }
  let resuming = false;       // 기존 대화로 시작 중 (시작되면 이전 대화를 불러옴)
  let features = [];          // 서버가 지원하는 선택 기능 (session.started)
  let currentChatId = null;   // 지금 연 대화 (session.started)
  const TYPE_LABEL = { web: '웹', cli: 'CLI', mcp: 'MCP' };

  function setConnState(text, ok) {
    el.connState.textContent = text;
    el.connState.classList.toggle('ok', !!ok);
  }

  function setStatus(text) {
    el.status.textContent = text || '';
  }

  function updateControls() {
    const open = ws && ws.readyState === WebSocket.OPEN;
    el.newChatBtn.disabled = !open || sessionStarted;
    el.listBtn.disabled = !open || !sessionStarted;
    el.input.disabled = !open || !sessionStarted;
    // 서버가 chat.steer를 지원하면 답을 기다리는 중에도 보내 진행 중인 요청에 끼워 넣는다
    el.sendBtn.disabled = !open || !sessionStarted || (waitingReply && !features.includes('chat.steer'));
  }

  function addMessage(kind, text) {
    const div = document.createElement('div');
    div.className = 'msg ' + kind;
    div.textContent = text;
    el.messages.appendChild(div);
    el.messages.scrollTop = el.messages.scrollHeight;
    return div;
  }

  // 만들어지고 있는 답변 (chat.delta). draft_id가 바뀌면 새로 시작하고, chat.reply·error가 오면 지운다
  let draft = null; // { id, el }

  function appendDraft(id, text) {
    if (!draft || draft.id !== id) {
      clearDraft();
      draft = { id, el: addMessage('assistant draft', '') };
    }
    draft.el.textContent += text;
    el.messages.scrollTop = el.messages.scrollHeight;
  }

  function clearDraft() {
    if (draft) draft.el.remove();
    draft = null;
  }

  function send(obj) {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(obj));
    }
  }

  function connect() {
    if (ws) {
      ws.onclose = null;
      ws.close();
    }
    sessionStarted = false;
    waitingReply = false;
    el.sessionInfo.textContent = '';
    setStatus('');
    const scheme = location.protocol === 'https:' ? 'wss' : 'ws';
    ws = new WebSocket(`${scheme}://${location.host}/ws/agent?token=${encodeURIComponent(token)}`);
    setConnState('연결 중…');
    updateControls();

    ws.onopen = () => {
      setConnState('연결됨', true);
      el.connectBtn.textContent = '재연결';
      updateControls();
      // 세션을 시작하기 전에 최근 대화 목록을 보여준다
      send({ type: 'chat.list', limit: 20 });
    };
    ws.onclose = () => {
      setConnState('연결 끊김');
      setStatus('연결이 끊어졌습니다. 재연결 버튼을 누르세요.');
      el.connectBtn.textContent = '재연결';
      sessionStarted = false;
      waitingReply = false;
      closeApproval();
      updateControls();
    };
    ws.onmessage = (event) => {
      let msg;
      try {
        msg = JSON.parse(event.data);
      } catch {
        return;
      }
      handle(msg);
    };
  }

  function handle(msg) {
    switch (msg.type) {
      case 'chat.list.result':
        renderChatList(Array.isArray(msg.items) ? msg.items : []);
        break;
      case 'session.started':
        sessionStarted = true;
        features = Array.isArray(msg.features) ? msg.features : [];
        el.chatListPanel.hidden = true;
        el.sessionInfo.textContent = `대화 ${msg.chat_id} · 모델 ${msg.model}`;
        el.messages.replaceChildren();
        draft = null;
        currentChatId = msg.chat_id;
        if (resuming) {
          send({ type: 'chat.history', limit: 20 });
        } else {
          addMessage('system', `새 대화 ${msg.chat_id} 시작`);
        }
        resuming = false;
        break;
      case 'chat.history.result':
        addMessage('system', `대화 ${msg.chat_id} 이어가기 — 이전 대화`);
        for (const m of Array.isArray(msg.messages) ? msg.messages : []) {
          addMessage(m.role === 'user' ? 'user' : 'assistant', m.text);
        }
        addMessage('system', '── 여기부터 이어서 ──');
        break;
      case 'chat.notice':
        // 요청 없이 온 알림 (백그라운드 명령의 끝, 예약 작업 결과). 답을 기다리는 상태는 바꾸지 않는다
        if (msg.chat_id === currentChatId) addMessage('assistant', msg.text);
        break;
      case 'agent.status': {
        const label = STATUS_TEXT[msg.state] || msg.state;
        setStatus(msg.detail ? `${label}: ${msg.detail}` : `${label}…`);
        break;
      }
      case 'tool.approval_request':
        openApproval(msg);
        break;
      case 'chat.delta':
        if (waitingReply && typeof msg.text === 'string') appendDraft(msg.draft_id, msg.text);
        break;
      case 'chat.reply':
        clearDraft();
        addMessage('assistant', msg.text);
        // 모델 답변과 무관하게 서버가 기록한 실제 결과
        if (Number(msg.tool_count) > 0) {
          const changes = Array.isArray(msg.changes) ? msg.changes : [];
          const done = changes.map((c) => (c.target ? `${c.target}(${c.name})` : c.name)).join(', ');
          addMessage('fact', `✎ 실제로 실행된 변경: ${done || '없음'}`);
        }
        if (Array.isArray(msg.tool_errors) && msg.tool_errors.length) {
          addMessage('warning', `⚠ 실행되지 않았거나 실패한 작업: ${summarizeToolErrors(msg.tool_errors)}`
            + ' — 답변 내용과 다르면 이 표시가 실제 결과입니다');
        }
        waitingReply = false;
        setStatus('');
        break;
      case 'error':
        if (msg.code === 'STEER_NOT_APPLIED') {
          // 끼워 넣지 못한 메시지: 진행 중인 요청의 끝이 아니므로 기다리는 상태를 그대로 둔다
          addMessage('error', `[${msg.code}] ${msg.message}`);
          break;
        }
        clearDraft();
        addMessage('error', `[${msg.code}] ${msg.message}`);
        resuming = false;
        waitingReply = false;
        setStatus('');
        break;
      default:
        break;
    }
    updateControls();
  }

  function summarizeToolErrors(toolErrors) {
    const counts = new Map();
    for (const e of toolErrors) {
      const key = `${e.name}(${e.error})`;
      counts.set(key, (counts.get(key) || 0) + 1);
    }
    return [...counts].map(([k, n]) => (n > 1 ? `${k} ×${n}` : k)).join(', ');
  }

  function relativeTime(iso) {
    const t = new Date(iso);
    if (Number.isNaN(t.getTime())) return '';
    const minutes = Math.floor((Date.now() - t.getTime()) / 60000);
    if (minutes < 1) return '방금';
    if (minutes < 60) return `${minutes}분 전`;
    if (t.toDateString() === new Date().toDateString()) return `${Math.floor(minutes / 60)}시간 전`;
    return t.toLocaleDateString('ko-KR', { month: 'numeric', day: 'numeric' });
  }

  function renderChatList(items) {
    el.chatList.replaceChildren();
    if (!items.length) {
      const empty = document.createElement('li');
      empty.className = 'muted';
      empty.textContent = '저장된 대화가 없습니다. 새 대화를 시작하세요.';
      el.chatList.appendChild(empty);
    }
    for (const c of items) {
      const li = document.createElement('li');
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'chat-item';
      const title = document.createElement('span');
      title.className = 'chat-title';
      title.textContent = c.title || '(제목 없음)';
      const meta = document.createElement('span');
      meta.className = 'chat-meta';
      const where = c.workspace_name && c.client_type !== 'web' ? ` · ${c.workspace_name}` : '';
      meta.textContent = `${TYPE_LABEL[c.client_type] || '-'}${where} · ${relativeTime(c.updated_at)} · 메시지 ${c.message_count}`
        + (c.running ? ' · 진행 중' : '');
      btn.append(title, meta);
      btn.addEventListener('click', () => startSession(c.chat_id));
      li.appendChild(btn);
      el.chatList.appendChild(li);
    }
    el.chatListPanel.hidden = sessionStarted;
  }

  function startSession(chatId) {
    resuming = chatId !== null;
    // chat.delta: 답변을 만들어지는 대로 받는다 (서버가 스트리밍일 때)
    send({ type: 'session.start', chat_id: chatId, client: { type: 'web', features: ['chat.delta'] } });
  }

  function openApproval(msg) {
    closeApproval();
    el.approvalTool.textContent = msg.tool_name;
    let args = msg.arguments;
    try {
      args = JSON.stringify(JSON.parse(msg.arguments), null, 2);
    } catch {
      // 원본 문자열 그대로 표시
    }
    el.approvalArgs.textContent = args;
    // 서버가 미리 확인한 검토할 점 (위험 명령, 지워지는 줄 등)
    const warnings = Array.isArray(msg.warnings) ? msg.warnings.filter((w) => typeof w === 'string') : [];
    el.approvalWarnings.replaceChildren(...warnings.map((w) => {
      const li = document.createElement('li');
      li.textContent = `⚠ ${w}`;
      return li;
    }));
    el.approvalWarnings.hidden = warnings.length === 0;
    let remaining = Number(msg.timeout_sec) || 60;
    el.approvalRemaining.textContent = remaining;
    const timer = setInterval(() => {
      remaining -= 1;
      el.approvalRemaining.textContent = Math.max(remaining, 0);
      if (remaining <= 0) {
        closeApproval();   // 서버가 시간 초과로 거절 처리한다
      }
    }, 1000);
    pendingApproval = { id: msg.approval_id, timer };
    el.approval.showModal();
  }

  function respondApproval(approved) {
    if (!pendingApproval) return;
    send({ type: 'approval.response', approval_id: pendingApproval.id, approved });
    closeApproval();
  }

  function closeApproval() {
    if (pendingApproval) {
      clearInterval(pendingApproval.timer);
      pendingApproval = null;
    }
    if (el.approval.open) {
      el.approval.close();
    }
  }

  function sendMessage() {
    const text = el.input.value.trim();
    if (waitingReply && sessionStarted && text && features.includes('chat.steer')) {
      addMessage('user', `${text} (진행 중에 보냄)`);
      send({ type: 'chat.steer', text });
      el.input.value = '';
      return;
    }
    if (!text || waitingReply || !sessionStarted) return;
    addMessage('user', text);
    send({ type: 'chat.send', text });
    el.input.value = '';
    waitingReply = true;
    updateControls();
  }

  el.connectForm.addEventListener('submit', (e) => {
    e.preventDefault();
    // 새로 입력한 토큰이 있으면 사용하고, 없으면 메모리의 토큰으로 재연결한다
    if (el.token.value) {
      token = el.token.value;
      el.token.value = '';
      el.token.placeholder = '토큰 입력됨 (바꾸려면 다시 입력)';
    }
    if (!token) {
      setStatus('토큰을 입력하세요.');
      return;
    }
    connect();
  });

  el.newChatBtn.addEventListener('click', () => startSession(null));
  // 연결 1개당 대화 1개이므로, 다른 대화로 바꾸려면 다시 연결해 목록부터 보여준다
  el.listBtn.addEventListener('click', () => {
    el.messages.replaceChildren();
    connect();
  });

  el.sendForm.addEventListener('submit', (e) => {
    e.preventDefault();
    sendMessage();
  });

  el.input.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
      e.preventDefault();
      sendMessage();
    }
  });

  el.approveBtn.addEventListener('click', () => respondApproval(true));
  el.rejectBtn.addEventListener('click', () => respondApproval(false));
  el.approval.addEventListener('cancel', (e) => {
    e.preventDefault();   // Esc로 닫지 않고 명시적으로 응답하게 한다
  });

  updateControls();
})();
