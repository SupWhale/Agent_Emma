// 앱 시작·창·메뉴·로그인·자동 업데이트 (docs/design/desktop-app-design.md 2.1, 4장).
// 창 하나 = 폴더 하나. 폴더를 열기 전의 창은 로그인·시작 화면을 보여 준다.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { app, BrowserWindow, clipboard, dialog, ipcMain, Menu, shell } from 'electron';
import updater from 'electron-updater';
import { readConfig, resolveSettings, toHttpBase, toWebSocketUrl, writeConfig } from './cli/config.js';
import { probe } from './cli/connect.js';
import { Controller, explainForApp } from './controller.js';
import { RecentFolders, samePath } from './recent.js';

const { autoUpdater } = updater;   // electron-updater는 CommonJS라 기본 import로 받는다
const here = path.dirname(fileURLToPath(import.meta.url));

/**
 * 스모크 모드 (사람이 창을 보지 않고 확인): EMMA_SMOKE=1이면 첫 화면이 그려지면 SMOKE_OK <화면>을 찍고 끝낸다.
 * EMMA_SMOKE_FOLDER를 주면 그 폴더로 서버에 연결해 SMOKE_CHAT <번호>, EMMA_SMOKE_UI=1이면 화면 확인(smokeUi),
 * EMMA_SMOKE_SEND를 주면 그 글을 보내 SMOKE_REPLY <결과 type> <답 앞 80자>. 실패하면 SMOKE_FAIL <이유>.
 */
const SMOKE = process.env.EMMA_SMOKE === '1';
/** 업데이트 확인 간격. */
const UPDATE_INTERVAL_MS = 6 * 60 * 60 * 1000;

/** webContents id → { win, controller(폴더를 열었으면), root(여는 중이거나 연 폴더) } */
const windows = new Map();
let recent = null;
let updateReady = null;      // 받아 둔 새 버전 { version }
let updateTimer = null;
let restarting = false;      // 업데이트로 다시 시작하는 중 (창 닫기 확인을 묻지 않음)

const settings = () => resolveSettings({});
const configured = () => {
  const s = settings();
  return Boolean(s.server && s.token);
};

function emitTo(win, event) {
  if (!win.isDestroyed()) win.webContents.send('emma:event', event);
}

function broadcast(event) {
  for (const entry of windows.values()) emitTo(entry.win, event);
}

function loaded(win) {
  return new Promise((resolve) => {
    if (!win.webContents.isLoading()) resolve();
    else win.webContents.once('did-finish-load', () => resolve());
  });
}

function createWindow() {
  const win = new BrowserWindow({
    width: 1200,
    height: 820,
    minWidth: 760,
    minHeight: 480,
    title: 'Emma',
    show: !SMOKE,
    webPreferences: {
      preload: path.join(here, 'preload.cjs'),
      contextIsolation: true,
      sandbox: true,
      nodeIntegration: false,
      spellcheck: false,
    },
  });
  const id = win.webContents.id;
  const entry = { win, controller: null, root: null };
  windows.set(id, entry);

  // 원격 페이지를 열지 않는다: 이동은 막고, 새 창은 http(s)만 기본 브라우저로 연다
  win.webContents.on('will-navigate', (e) => e.preventDefault());
  win.webContents.setWindowOpenHandler(({ url }) => {
    openExternal(url);
    return { action: 'deny' };
  });
  win.on('focus', () => win.flashFrame(false));
  win.on('close', (e) => {
    if (restarting || !entry.controller?.busy) return;
    const choice = dialog.showMessageBoxSync(win, {
      type: 'question', buttons: ['닫기', '취소'], defaultId: 1, cancelId: 1,
      message: '작업 중입니다. 닫을까요?',
      detail: '닫으면 진행 중인 작업과 이 창에서 시작한 백그라운드 명령이 멈춥니다.',
    });
    if (choice !== 0) e.preventDefault();
  });
  win.on('closed', () => {
    entry.controller?.close();
    windows.delete(id);
  });
  win.loadFile(path.join(here, 'renderer', 'index.html'));
  return entry;
}

function entryOf(win) {
  return win ? windows.get(win.webContents.id) : undefined;
}

function folderEntry(entry) {
  if (!entry.controller) throw new Error('폴더를 먼저 여세요');
  return entry.controller;
}

function stateOf(entry) {
  const s = settings();
  return {
    configured: configured(),
    server: s.server ?? '',
    version: app.getVersion(),
    recent: recent.list(),
    folder: entry.controller ? entry.controller.state() : null,
    update: updateReady,
  };
}

/** 로그인: 형식을 확인하고 핸드셰이크로 주소·토큰을 확인한 뒤에만 pa와 같은 config.json에 저장한다. */
async function login(server, token) {
  const current = readConfig();
  const s = String(server ?? '').trim();
  const t = String(token ?? '').trim() || current.token;   // 비우면 저장된 토큰을 그대로 쓴다
  if (!s || !t) throw new Error('서버 주소와 토큰이 모두 필요합니다');
  const url = toWebSocketUrl(s, t);
  const r = await probe(url);
  if (!r.ok) throw new Error(explainForApp(r));
  writeConfig({ ...current, server: s, token: t });
  startAutoUpdate();
  return { configured: true, server: s };
}

/** 폴더 열기. 이미 열린 폴더면 그 창을 앞으로, 이 창이 이미 폴더 창이면 새 창에서 연다. */
async function openFolder(entry, folder) {
  const root = path.resolve(String(folder ?? ''));
  let isDir = false;
  try {
    isDir = fs.statSync(root).isDirectory();
  } catch {
    // 아래에서 안내
  }
  if (!isDir) {
    recent.remove(root);
    throw new Error(`폴더가 없습니다: ${root}`);
  }
  if (!configured()) throw new Error('먼저 서버 주소와 토큰을 입력하세요');
  for (const other of windows.values()) {
    if (other.root && samePath(other.root, root)) {
      if (other !== entry) {
        if (other.win.isMinimized()) other.win.restore();
        other.win.focus();
      }
      return { focused: true, folder: other.controller?.state() ?? null };
    }
  }
  const target = entry.root ? createWindow() : entry;
  target.root = root;
  let controller = null;
  try {
    await loaded(target.win);
    controller = new Controller({
      root,
      settings: settings(),
      version: app.getVersion(),
      emit: (event) => emitTo(target.win, event),
      onApproval: () => {
        if (!target.win.isDestroyed() && !target.win.isFocused()) target.win.flashFrame(true);
      },
    });
    const state = await controller.open();
    target.controller = controller;
    target.win.setTitle(`${state.workspace} — Emma`);
    recent.add(root);
    emitTo(target.win, { type: 'folder', ...state });
    controller.refreshChats().catch(() => {});
    return { opened: true, newWindow: target !== entry, folder: state };
  } catch (e) {
    target.root = null;
    controller?.close();
    if (target !== entry && !target.win.isDestroyed()) target.win.close();
    throw e;
  }
}

async function pickFolder(entry) {
  const r = await dialog.showOpenDialog(entry.win, { title: '폴더 열기', properties: ['openDirectory'] });
  if (r.canceled || !r.filePaths.length) return null;
  return openFolder(entry, r.filePaths[0]);
}

function openExternal(url) {
  let u;
  try {
    u = new URL(String(url));
  } catch {
    return false;
  }
  if (u.protocol !== 'http:' && u.protocol !== 'https:') return false;
  shell.openExternal(u.toString());
  return true;
}

/** 받아 둔 새 버전으로 다시 시작. 작업 중인 창이 있으면 묻는다. */
function restartToUpdate(win) {
  if (!updateReady) return false;
  const busy = [...windows.values()].some((e) => e.controller?.busy);
  if (busy) {
    const choice = dialog.showMessageBoxSync(win, {
      type: 'question', buttons: ['다시 시작', '취소'], defaultId: 1, cancelId: 1,
      message: '작업 중인 창이 있습니다. 다시 시작할까요?',
    });
    if (choice !== 0) return false;
  }
  restarting = true;
  for (const e of windows.values()) e.controller?.close();
  setImmediate(() => autoUpdater.quitAndInstall());
  return true;
}

/**
 * 자동 업데이트 (설치본만, 4.4): 로그인한 서버의 /app/에서 시작할 때와 6시간마다 확인하고 백그라운드로 받는다.
 * 다 받으면 모든 창에 알리고, [다시 시작]을 누르지 않으면 앱을 끌 때 설치된다. 확인 실패(서버 꺼짐, 이전 서버라 404)는 조용히 넘어간다.
 */
function startAutoUpdate() {
  if (!app.isPackaged || SMOKE || updateTimer || !configured()) return;
  autoUpdater.setFeedURL({ provider: 'generic', url: `${toHttpBase(settings().server)}/app/` });
  autoUpdater.autoDownload = true;
  autoUpdater.autoInstallOnAppQuit = true;
  autoUpdater.on('update-downloaded', (info) => {
    updateReady = { version: info.version };
    broadcast({ type: 'update', ...updateReady });
  });
  autoUpdater.on('error', () => {});
  const check = () => autoUpdater.checkForUpdates().catch(() => {});
  check();
  updateTimer = setInterval(check, UPDATE_INTERVAL_MS);
}

/** 렌더러가 부를 수 있는 것 (preload의 window.emma와 같은 목록). */
const METHODS = {
  state: (entry) => stateOf(entry),
  login: (_entry, server, token) => login(server, token),
  openFolder: (entry) => pickFolder(entry),
  openRecent: (entry, folder) => openFolder(entry, folder),
  forgetRecent: (_entry, folder) => {
    recent.remove(String(folder ?? ''));
    return recent.list();
  },
  newWindow: () => {
    createWindow();
    return true;
  },
  send: (entry, text) => folderEntry(entry).send(text),
  cancel: (entry) => folderEntry(entry).cancel(),
  answer: (entry, id, value) => folderEntry(entry).answer(String(id), String(value)),
  setMode: (entry, mode) => folderEntry(entry).setMode(mode === 'auto' ? 'auto' : 'ask'),
  newChat: (entry) => folderEntry(entry).newChat(),
  resume: (entry, chatId) => folderEntry(entry).resume(chatId),
  listChats: (entry, options) => folderEntry(entry).refreshChats({
    all: Boolean(options?.all), query: typeof options?.query === 'string' ? options.query : '' }),
  reconnect: (entry) => folderEntry(entry).reconnect(),
  openLink: (_entry, url) => openExternal(url),
  copy: (_entry, text) => {
    clipboard.writeText(String(text ?? ''));
    return true;
  },
  restart: (entry) => restartToUpdate(entry.win),
};

ipcMain.handle('emma', async (event, method, ...args) => {
  const entry = windows.get(event.sender.id);
  if (!entry || typeof method !== 'string' || !Object.hasOwn(METHODS, method)) {
    return { ok: false, error: `알 수 없는 요청입니다: ${method}` };
  }
  try {
    return { ok: true, value: await METHODS[method](entry, ...args) };
  } catch (e) {
    return { ok: false, error: String(e?.message ?? e) };
  }
});

function buildMenu() {
  const run = (win, fn) => {
    const entry = entryOf(win);
    if (!entry) return;
    Promise.resolve().then(() => fn(entry)).catch((e) => emitTo(entry.win, { type: 'error', text: e.message }));
  };
  Menu.setApplicationMenu(Menu.buildFromTemplate([
    { label: '파일', submenu: [
      { label: '폴더 열기…', accelerator: 'CmdOrCtrl+O', click: (_item, win) => run(win, pickFolder) },
      { label: '새 창', accelerator: 'CmdOrCtrl+Shift+N', click: () => createWindow() },
      { type: 'separator' },
      { label: '서버 연결 설정…', click: (_item, win) => run(win, (e) => emitTo(e.win, { type: 'menu', action: 'login' })) },
      { type: 'separator' },
      { role: 'quit', label: '끝내기' },
    ] },
    { label: '편집', submenu: [
      { role: 'undo', label: '실행 취소' }, { role: 'redo', label: '다시 실행' }, { type: 'separator' },
      { role: 'cut', label: '잘라내기' }, { role: 'copy', label: '복사' }, { role: 'paste', label: '붙여넣기' },
      { role: 'selectAll', label: '모두 선택' },
    ] },
    { label: '보기', submenu: [
      { role: 'reload', label: '다시 불러오기' }, { role: 'toggleDevTools', label: '개발자 도구' }, { type: 'separator' },
      { role: 'resetZoom', label: '원래 크기' }, { role: 'zoomIn', label: '확대' }, { role: 'zoomOut', label: '축소' },
    ] },
    { label: '도움말', submenu: [{ label: `Emma ${app.getVersion()}`, enabled: false }] },
  ]));
}

/**
 * 화면 확인 (EMMA_SMOKE_UI=1, 폴더를 연 뒤): 모델을 부르지 않고 이 창의 BridgeUi로 답 조각·도구 줄·미리보기·승인 카드·답을
 * 보내고, 승인 카드의 첫 버튼(승인)을 눌러 답이 돌아오는지와 화면 배치를 본다. SMOKE_UI <승인 답> <화면 요약 JSON>
 */
async function smokeUi(entry) {
  const js = (code) => entry.win.webContents.executeJavaScript(code);
  const pause = (ms) => new Promise((r) => setTimeout(r, ms));
  const c = entry.controller;
  const answer = '# 확인\n\n```js\nconst a = 1;\n```\n\n- 하나\n  - 둘';
  c.emit({ type: 'draft', id: 'smoke-1', text: answer.slice(0, 12) });
  c.ui.toolStart('shell_exec', { command: 'echo hi' });
  c.ui.preview(['$ echo hi', '  (작업 디렉터리: 확인용)', '⚠ 확인용 경고']);
  const asking = c.ui.ask('승인할까요? [y] 승인 / [n] 거절 / [w] 이 폴더에서 이 명령 항상 승인 / [a] 지금부터 자동 허가 › ', 30_000);
  for (let i = 0; i < 50 && !(await js('Boolean(document.querySelector(".card .actions button"))')); i++) await pause(100);
  await js('document.querySelector(".card .actions button").click()');
  const result = await asking;
  c.ui.toolDone('shell_exec', { command: 'echo hi' }, '{"exit_code":0,"stdout":"hi\\n","stderr":""}');
  c.emit({ type: 'draft', id: 'smoke-2', text: answer });
  await pause(200);
  c.emit({ type: 'reply', text: answer, facts: ['✎ 실제로 실행된 변경: 없음'] });
  await pause(300);
  console.log(`SMOKE_UI ${result} ${await domSummary(entry)}`);
}

/** 스모크용 화면 요약. */
function domSummary(entry) {
  return entry.win.webContents.executeJavaScript(`JSON.stringify({
    cards: document.querySelectorAll('.card.done').length,
    buttons: document.querySelectorAll('.card .actions button').length,
    tools: document.querySelectorAll('.tool').length,
    code: document.querySelectorAll('.msg .md-code').length,
    nested: document.querySelectorAll('.msg li ul').length,
    facts: document.querySelectorAll('.facts').length,
    assistant: document.querySelectorAll('.msg.assistant').length,
    drafting: document.querySelectorAll('.msg.draft').length,
    statusBelowInput: document.getElementById('statusbar').getBoundingClientRect().top
      >= document.getElementById('input').getBoundingClientRect().bottom,
    workspace: !document.getElementById('workspace').hidden,
  })`);
}

function smoke(entry) {
  const fail = (why) => {
    console.log(`SMOKE_FAIL ${why}`);
    app.exit(1);
  };
  entry.win.webContents.on('console-message', (event) => {
    if (event.level === 'error') console.log(`SMOKE_CONSOLE ${event.message}`);
  });
  entry.win.webContents.once('did-fail-load', (_e, code, desc) => fail(`${code} ${desc}`));
  entry.win.webContents.once('did-finish-load', async () => {
    try {
      // 렌더러 스크립트가 첫 화면을 그렸는지 (body의 data-ready)
      let ready = '';
      for (let i = 0; i < 50 && !ready; i++) {
        ready = await entry.win.webContents.executeJavaScript('document.body.dataset.ready || ""');
        if (!ready) await new Promise((r) => setTimeout(r, 100));
      }
      if (!ready) return fail('renderer did not draw the first screen');
      const folder = process.env.EMMA_SMOKE_FOLDER;
      if (!folder) {
        console.log(`SMOKE_OK ${ready}`);
        return app.quit();
      }
      const r = await openFolder(entry, folder);
      console.log(`SMOKE_CHAT ${r.folder.chatId}`);
      if (process.env.EMMA_SMOKE_UI === '1') await smokeUi(entry);
      const text = process.env.EMMA_SMOKE_SEND;
      if (text) {
        const reply = await entry.controller.send(text);
        await new Promise((r) => setTimeout(r, 300));
        console.log(`SMOKE_REPLY ${reply.done} ${String(reply.text ?? '').replace(/\s+/g, ' ').slice(0, 80)}`);
        console.log(`SMOKE_VIEW ${await domSummary(entry)}`);
      }
      app.quit();
    } catch (e) {
      fail(e.message);
    }
  });
}

if (!SMOKE && !app.requestSingleInstanceLock()) {
  app.quit();
} else {
  // 두 번째로 실행하면 이미 떠 있는 앱에 새 창을 연다
  app.on('second-instance', () => createWindow().win.focus());
  app.whenReady().then(() => {
    recent = new RecentFolders(path.join(app.getPath('userData'), 'recent.json'));
    buildMenu();
    const first = createWindow();
    if (SMOKE) smoke(first);
    startAutoUpdate();
  });
  app.on('window-all-closed', () => app.quit());
}
