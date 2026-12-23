import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { ToolRunner } from '../src/tools/index.js';
import { rejectsWithCode, tempDir } from './helpers.js';

test('P3 file_search: 제외 디렉터리·바이너리 건너뜀, glob, max_results', async () => {
  const root = tempDir();
  const w = (p, c) => {
    fs.mkdirSync(path.dirname(path.join(root, p)), { recursive: true });
    fs.writeFileSync(path.join(root, p), c);
  };
  w('src/A.java', 'class A {\r\n  // TODO fix\r\n}\n');
  w('src/b.js', '// TODO js\n');
  w('node_modules/x/index.js', '// TODO hidden\n');
  w('.git/config', 'TODO git\n');
  w('bin.dat', Buffer.from([0x54, 0x4f, 0x44, 0x4f, 0x00, 0x01]));
  const r = new ToolRunner({ root, shell: null, maxOutputChars: 8000 });

  const all = JSON.parse(await r.run('file_search', { pattern: 'TODO' }));
  assert.deepEqual(all.matches.map((m) => m.path).sort(), ['src/A.java', 'src/b.js']);
  assert.equal(all.truncated, false);
  const java = all.matches.find((m) => m.path === 'src/A.java');
  assert.equal(java.line, 2);
  assert.equal(java.text, '  // TODO fix');

  const onlyJava = JSON.parse(await r.run('file_search', { pattern: 'TODO', glob: '*.java' }));
  assert.deepEqual(onlyJava.matches.map((m) => m.path), ['src/A.java']);

  const limited = JSON.parse(await r.run('file_search', { pattern: 'TODO', max_results: 1 }));
  assert.equal(limited.matches.length, 1);
  assert.equal(limited.truncated, true);

  await rejectsWithCode(assert, () => r.run('file_search', { pattern: '(' }), 'INVALID_ARGUMENTS');
  await rejectsWithCode(assert, () => r.run('file_search', { pattern: 'x', path: '../' }), 'PATH_NOT_ALLOWED');
});
