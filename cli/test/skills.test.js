import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { Approver } from '../src/approval.js';
import { resolveShell } from '../src/platform.js';
import { Session } from '../src/session.js';
import { MAX_SKILL_BYTES, SKILLS_DIR, loadSkills } from '../src/skills.js';
import { ToolRunner } from '../src/tools/index.js';
import { FakeWebSocket, fakeUi } from './fakes.js';
import { tempDir } from './helpers.js';

function writeSkill(root, dir, content) {
  fs.mkdirSync(path.join(root, SKILLS_DIR, dir), { recursive: true });
  if (content !== null) fs.writeFileSync(path.join(root, SKILLS_DIR, dir, 'SKILL.md'), content);
}

test('P1 .agents/skills의 SKILL.md 원문을 폴더 이름순으로, 없거나 큰 것은 건너뜀', () => {
  const root = tempDir();
  assert.deepEqual(loadSkills(root), []);
  writeSkill(root, 'b-deploy', '---\ndescription: 배포\n---\n절차');
  writeSkill(root, 'a-build', '---\ndescription: 빌드\n---\n절차');
  writeSkill(root, 'no-file', null);
  writeSkill(root, 'huge', 'x'.repeat(MAX_SKILL_BYTES + 1));
  fs.writeFileSync(path.join(root, SKILLS_DIR, 'loose.md'), '폴더가 아님');
  assert.deepEqual(loadSkills(root), [
    { dir: 'a-build', content: '---\ndescription: 빌드\n---\n절차' },
    { dir: 'b-deploy', content: '---\ndescription: 배포\n---\n절차' },
  ]);
});

async function connected(skills) {
  FakeWebSocket.instances = [];
  const ui = fakeUi();
  const session = new Session({
    url: 'ws://test/ws/agent?token=t', runner: new ToolRunner({ root: tempDir(), shell: resolveShell() }), ui,
    approver: new Approver({ mode: 'ask', ui }),
    client: { version: '0.5.0', workspaceName: 'proj', os: 'darwin', shell: 'zsh', workspaceKey: '0123456789abcdef', skills },
    WebSocketImpl: FakeWebSocket, reconnect: { attempts: 0, delayMs: 10 },
  });
  await session.connect();
  return { session, ws: FakeWebSocket.instances[0] };
}

test('P1 프로젝트 스킬은 session.start의 client와 host.register에 실리고, 없으면 skills를 보내지 않음', async () => {
  const skills = [{ dir: 'deploy', content: '---\ndescription: 배포\n---\n절차' }];
  const { session, ws } = await connected(skills);
  session.start(null);
  assert.deepEqual((await ws.next('session.start')).client.skills, skills);
  session.register({ name: 'mac-proj' });
  assert.deepEqual((await ws.next('host.register')).skills, skills);

  const plain = await connected([]);
  plain.session.start(null);
  assert.equal('skills' in (await plain.ws.next('session.start')).client, false);
});

test('P1 pa chats --search: chat.list에 query를 실음', async () => {
  const { session, ws } = await connected([]);
  const listed = session.listChats({ workspaceKey: 'abc', limit: 5, query: 'deploy 실패' });
  const req = await ws.next('chat.list');
  assert.equal(req.query, 'deploy 실패');
  ws.push({ type: 'chat.list.result', items: [{ chat_id: 9 }], has_more: false });
  assert.deepEqual((await listed).items, [{ chat_id: 9 }]);
  const all = session.listChats({ limit: 5 });
  assert.equal('query' in await ws.next('chat.list'), false);
  ws.push({ type: 'chat.list.result', items: [], has_more: false });
  await all;
});
