import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { MAX_RECENT, RecentFolders, samePath } from '../app/recent.js';
import { tempDir } from './fakes.js';

test('최근 폴더: 최근 것부터, 같은 폴더는 앞으로, 10개까지, 없는 폴더는 보여 주지 않음', () => {
  const base = tempDir();
  const recent = new RecentFolders(path.join(base, 'data', 'recent.json'));
  assert.deepEqual(recent.list(), []);
  const dirs = Array.from({ length: MAX_RECENT + 2 }, (_, i) => fs.mkdirSync(path.join(base, `p${i}`), { recursive: true })
    ?? path.join(base, `p${i}`));
  for (const d of dirs) recent.add(d);
  assert.equal(recent.list().length, MAX_RECENT);
  assert.equal(recent.list()[0], dirs.at(-1));

  recent.add(dirs[5]);
  assert.equal(recent.list()[0], dirs[5]);
  assert.equal(recent.list().filter((d) => samePath(d, dirs[5])).length, 1);

  fs.rmSync(dirs[5], { recursive: true });
  assert.ok(!recent.list().includes(dirs[5]));
  recent.remove(dirs.at(-1));
  assert.ok(!recent.list().includes(dirs.at(-1)));
});

test('같은 폴더 판단: Windows는 대소문자를 가리지 않음', () => {
  assert.equal(samePath('C:\\Work\\Proj', 'c:\\work\\proj', 'win32'), true);
  assert.equal(samePath('/work/Proj', '/work/proj', 'linux'), false);
  assert.equal(samePath('/work/proj/', '/work/proj', 'linux'), true);
});
