import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

/** 테스트용 임시 디렉터리 (realpath 기준). */
export function tempDir(prefix = 'pa-test-') {
  return fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
}

/** ToolError 코드 검사. */
export async function rejectsWithCode(assert, fn, code) {
  await assert.rejects(async () => fn(), (e) => {
    assert.equal(e.code, code, `expected ${code}, got ${e.code}: ${e.message}`);
    return true;
  });
}
