import fs from 'node:fs';
import path from 'node:path';

/** 최근 폴더 수. */
export const MAX_RECENT = 10;

/** 같은 폴더인지 (Windows는 대소문자를 가리지 않음). */
export function samePath(a, b, platform = process.platform) {
  const na = path.resolve(a);
  const nb = path.resolve(b);
  return platform === 'win32' ? na.toLowerCase() === nb.toLowerCase() : na === nb;
}

function isDirectory(p) {
  try {
    return fs.statSync(p).isDirectory();
  } catch {
    return false;
  }
}

/** 시작 화면의 최근 폴더 (userData/recent.json, 최근 것부터 10개). 지금 없는 폴더는 보여 주지 않는다. */
export class RecentFolders {
  constructor(file) {
    this.file = file;
  }

  #read() {
    try {
      const list = JSON.parse(fs.readFileSync(this.file, 'utf8'));
      return Array.isArray(list) ? list.filter((p) => typeof p === 'string' && p) : [];
    } catch {
      return [];
    }
  }

  #write(list) {
    fs.mkdirSync(path.dirname(this.file), { recursive: true });
    fs.writeFileSync(this.file, `${JSON.stringify(list, null, 2)}\n`);
  }

  list() {
    return this.#read().filter(isDirectory);
  }

  add(folder) {
    const list = [folder, ...this.#read().filter((p) => !samePath(p, folder))].slice(0, MAX_RECENT);
    this.#write(list);
    return list;
  }

  remove(folder) {
    const list = this.#read().filter((p) => !samePath(p, folder));
    this.#write(list);
    return list;
  }
}
