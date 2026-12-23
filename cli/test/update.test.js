import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { installedBuild, startAutoUpdate } from '../src/update.js';
import { tempDir } from './helpers.js';

/** 설정 폴더를 임시 폴더로 (configDir: Windows는 APPDATA, 그 외는 XDG_CONFIG_HOME). */
function setup({ serverBuild = 'b2', status = 200 } = {}) {
  const home = tempDir();
  const env = { XDG_CONFIG_HOME: home, APPDATA: home };
  const dir = path.join(home, 'personal-agent');
  const fetched = [];
  const spawned = [];
  const deps = {
    server: '100.1.2.3',
    env,
    fetchImpl: async (url) => {
      fetched.push(url);
      return { ok: status === 200, status, json: async () => ({ build: serverBuild }) };
    },
    spawnImpl: (cmd, args, opts) => {
      spawned.push({ cmd, args, opts });
      return { pid: 4242, on() {}, unref() {} };
    },
    alive: () => false,
  };
  const stateFile = path.join(dir, 'update.json');
  const writeState = (state) => {
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(stateFile, typeof state === 'string' ? state : JSON.stringify(state));
  };
  return { deps, dir, stateFile, fetched, spawned, writeState };
}

test('build.json: 서버 묶음으로 설치했을 때만 build가 있다', () => {
  const dir = tempDir();
  const file = path.join(dir, 'build.json');
  assert.equal(installedBuild(file), null);
  fs.writeFileSync(file, '{ "build": "abc1234def" }\n');
  assert.equal(installedBuild(file), 'abc1234def');
});

test('저장소 링크로 설치한 개발본은 서버에 묻지도 않는다', async () => {
  const s = setup();
  const r = startAutoUpdate({ ...s.deps, installed: null });
  assert.equal(r.note, null);
  assert.equal(await r.done, false);
  assert.deepEqual(s.fetched, []);
});

test('서버와 build가 같으면 설치하지 않는다', async () => {
  const s = setup({ serverBuild: 'b1' });
  const r = startAutoUpdate({ ...s.deps, installed: 'b1' });
  assert.equal(await r.done, false);
  assert.deepEqual(s.fetched, ['http://100.1.2.3:8088/cli/version.json']);
  assert.deepEqual(s.spawned, []);
});

test('자동 업데이트를 모르는 이전 서버(404)나 닿지 않는 서버면 조용히 넘어간다', async () => {
  const s = setup({ status: 404 });
  assert.equal(await startAutoUpdate({ ...s.deps, installed: 'b1' }).done, false);
  const down = setup();
  const r = startAutoUpdate({ ...down.deps, installed: 'b1', fetchImpl: async () => { throw new Error('ECONNREFUSED'); } });
  assert.equal(await r.done, false);
  assert.deepEqual([...s.spawned, ...down.spawned], []);
  assert.equal(fs.existsSync(s.stateFile), false);
});

test('build가 다르면 서버 묶음을 npm으로 백그라운드 설치하고 기록을 남긴다', async () => {
  const s = setup();
  const r = startAutoUpdate({ ...s.deps, installed: 'b1', now: 1000 });
  assert.equal(r.note, null);
  assert.equal(await r.done, true);
  assert.equal(s.spawned.length, 1);
  const { cmd, args, opts } = s.spawned[0];
  assert.equal(cmd, 'npm');
  assert.deepEqual(args, ['install', '-g', 'http://100.1.2.3:8088/cli/pa.tgz']);
  assert.equal(opts.detached, true);   // pa가 끝나도 설치는 계속
  assert.deepEqual(JSON.parse(fs.readFileSync(s.stateFile, 'utf8')), { build: 'b2', pid: 4242, startedAt: 1000 });
  assert.equal(fs.existsSync(path.join(s.dir, 'update.log')), true);
});

test('다음 실행: 받은 build로 바뀌었으면 성공을 알리고 기록을 지운다', async () => {
  const s = setup();
  s.writeState({ build: 'b2', pid: 4242, startedAt: 1000 });
  const r = startAutoUpdate({ ...s.deps, installed: 'b2' });
  assert.match(r.note, /새 버전\(b2\)으로 업데이트했습니다/);
  assert.equal(await r.done, false);
  assert.equal(fs.existsSync(s.stateFile), false);
  assert.deepEqual(s.spawned, []);
});

test('npm이 아직 받는 중이면 알리지도 다시 시작하지도 않는다', async () => {
  const s = setup();
  s.writeState({ build: 'b2', pid: 4242, startedAt: 1000 });
  const r = startAutoUpdate({ ...s.deps, installed: 'b1', now: 1000 + 60_000, alive: (pid) => pid === 4242 });
  assert.equal(r.note, null);
  assert.equal(await r.done, false);
  assert.deepEqual(s.fetched, []);
  assert.equal(fs.existsSync(s.stateFile), true);
});

test('다음 실행: npm이 끝났는데 그대로면 실패를 알리고 다시 시도한다', async () => {
  const s = setup();
  s.writeState({ build: 'b2', pid: 4242, startedAt: 1000 });
  const r = startAutoUpdate({ ...s.deps, installed: 'b1', now: 5000 });
  assert.match(r.note, /자동 업데이트에 실패했습니다/);
  assert.ok(r.note.includes(path.join(s.dir, 'update.log')));
  assert.ok(r.note.includes('npm install -g http://100.1.2.3:8088/cli/pa.tgz'));
  assert.equal(await r.done, true);
  assert.equal(JSON.parse(fs.readFileSync(s.stateFile, 'utf8')).startedAt, 5000);
});

test('10분이 지난 기록은 npm이 살아 보여도(pid 재사용) 실패로 본다', () => {
  const s = setup();
  s.writeState({ build: 'b2', pid: 4242, startedAt: 0 });
  const r = startAutoUpdate({ ...s.deps, installed: 'b1', now: 10 * 60 * 1000 + 1, alive: () => true });
  assert.match(r.note, /실패했습니다/);
});

test('읽을 수 없는 기록은 실패로 보고 지운다 (남으면 다시는 업데이트하지 못함)', async () => {
  const s = setup();
  s.writeState('');
  const r = startAutoUpdate({ ...s.deps, installed: 'b1' });
  assert.match(r.note, /실패했습니다/);
  assert.equal(await r.done, true);
});

test('동시에 시작한 두 pa 중 하나만 설치한다', async () => {
  const s = setup();
  const a = startAutoUpdate({ ...s.deps, installed: 'b1' });
  const b = startAutoUpdate({ ...s.deps, installed: 'b1' });
  assert.deepEqual((await Promise.all([a.done, b.done])).sort(), [false, true]);
  assert.equal(s.spawned.length, 1);
});

test('npm을 실행하지 못하면 다음 실행에서 실패로 알린다', async () => {
  const s = setup();
  const r = startAutoUpdate({ ...s.deps, installed: 'b1', spawnImpl: () => { throw new Error('EINVAL'); } });
  assert.equal(await r.done, false);
  assert.equal(JSON.parse(fs.readFileSync(s.stateFile, 'utf8')).pid, null);
  assert.match(startAutoUpdate({ ...s.deps, installed: 'b1' }).note, /실패했습니다/);
});
