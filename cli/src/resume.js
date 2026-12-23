import { sanitize } from './ui.js';

const TITLE_CHARS = 40;
const HISTORY_CHARS = 500;
const TYPE_LABEL = { cli: 'cli', web: 'web', mcp: 'mcp' };

/** 마지막 활동 시각을 짧게: 방금 / N분 전 / N시간 전 / 어제 HH:MM / MM/DD / YYYY/MM/DD */
export function relativeTime(iso, now = new Date()) {
  const t = new Date(iso);
  if (Number.isNaN(t.getTime())) return '';
  const pad = (n) => String(n).padStart(2, '0');
  const minutes = Math.floor((now - t) / 60000);
  if (minutes < 1) return '방금';
  if (minutes < 60) return `${minutes}분 전`;
  const sameDay = t.toDateString() === now.toDateString();
  if (sameDay) return `${Math.floor(minutes / 60)}시간 전`;
  const yesterday = new Date(now);
  yesterday.setDate(now.getDate() - 1);
  if (t.toDateString() === yesterday.toDateString()) return `어제 ${pad(t.getHours())}:${pad(t.getMinutes())}`;
  if (t.getFullYear() === now.getFullYear()) return `${pad(t.getMonth() + 1)}/${pad(t.getDate())}`;
  return `${t.getFullYear()}/${pad(t.getMonth() + 1)}/${pad(t.getDate())}`;
}

function cut(text, n) {
  const s = sanitize(text ?? '').replace(/\s+/g, ' ').trim();
  return s.length <= n ? s : `${s.slice(0, n)}…`;
}

/** 대화 목록 표. numbered면 선택용 [1], [2]… 번호를 붙인다. */
export function formatChatTable(items, { numbered = false, now = new Date() } = {}) {
  return items.map((c, i) => {
    const head = numbered ? `[${i + 1}]`.padEnd(5) : '';
    const when = relativeTime(c.updated_at, now).padEnd(11);
    const type = (TYPE_LABEL[c.client_type] ?? '-').padEnd(4);
    const where = c.workspace_name && c.client_type !== 'web' ? ` (${cut(c.workspace_name, 20)})` : '';
    const running = c.running ? ' · 진행 중' : '';
    return `  ${head}chat ${String(c.chat_id).padEnd(6)} ${when} ${type} ${cut(c.title, TITLE_CHARS)}${where}${running}`;
  });
}

/** 이어가기 때 보여줄 직전 대화. 메시지당 500자에서 자름. */
export function formatHistory(messages) {
  return messages.map((m) => (m.role === 'user'
    ? `  › ${cut(m.text, HISTORY_CHARS)}`
    : `  ${cut(m.text, HISTORY_CHARS)}`));
}

/** 이 폴더(workspace_key)의 가장 최근 cli 대화 번호. 없으면 null. */
export async function findContinueChat(session, workspaceKey) {
  const { items } = await session.listChats({ clientType: 'cli', workspaceKey, limit: 1 });
  return items.length ? items[0].chat_id : null;
}

/**
 * 목록에서 대화 고르기. 번호를 입력하면 그 chat_id, Enter면 null(새 대화), 잘못된 번호면 다시 묻는다.
 * ui.ask가 null(입력 끝)을 주면 null.
 */
export async function pickChat(ui, items, now = new Date()) {
  if (!items.length) {
    ui.print('이어갈 대화가 없습니다. 새 대화를 시작합니다.');
    return null;
  }
  ui.print('최근 대화:');
  for (const line of formatChatTable(items, { numbered: true, now })) ui.print(line);
  for (;;) {
    const answer = await ui.ask(`이어갈 대화 번호 (1~${items.length}, Enter: 새 대화) › `);
    if (answer === null) return null;
    const a = answer.trim();
    if (a === '') return null;
    const n = Number(a);
    if (Number.isInteger(n) && n >= 1 && n <= items.length) return items[n - 1].chat_id;
    ui.print(`1~${items.length} 사이의 번호를 입력하세요.`);
  }
}
