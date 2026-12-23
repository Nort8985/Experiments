const { app, BrowserWindow, Menu, ipcMain } = require('electron');
const path = require('path');
const fs = require('fs');
const {
  chooseGameFile,
  downloadGame,
  looksLikeGame,
  parseVersion,
  sha256File,
  describeError,
  sleep
} = require('./updater');
const { Host, Client, decodeCode, DEFAULT_PORT } = require('./multiplayer');

// Игра по кнопке «Обновить игру» уходит на этот URL (ветка location.protocol
// === "file:" в index.html); здесь навигация перехватывается — тот же
// паттерн «взаимодействие только через URL-перехват», что и в Android.
const UPDATE_URL_PREFIX = 'https://spider-swing-desktop.local/__update';
const BUNDLED_GAME = path.join(__dirname, 'index.html');

let currentGameFile = null;
let updating = false;

function updatedGamePath() {
  return path.join(app.getPath('userData'), 'game', 'index.html');
}

// Тост в игре: #toast управляется из игры (функция D внутри IIFE, наружу не
// выходит) — дублируем её поведение напрямую в DOM.
function toast(win, msg, ms = 3500) {
  const js =
    '(()=>{try{const t=document.getElementById("toast");if(!t)return;' +
    't.textContent=' + JSON.stringify(String(msg)) + ';' +
    't.classList.add("show");clearTimeout(window.__deskToast);' +
    'window.__deskToast=setTimeout(()=>t.classList.remove("show"),' + (ms | 0) +
    ');}catch(e){}})()';
  win.webContents.executeJavaScript(js).catch(() => {});
}

async function runUpdate(win) {
  if (updating) return;
  updating = true;
  const updated = updatedGamePath();
  toast(win, 'Проверка обновления…', 6000);
  try {
    // 1) Скачивание с ретраями (зеркало UpdateManager.kt).
    const { buf, sha } = await downloadGame();
    const html = buf.toString('utf8');

    // 2) Ответ должен быть игровой страницей.
    if (!looksLikeGame(html)) {
      throw new Error('Сервер вернул не игровую страницу — обновление отменено');
    }

    // 3) SHA-256 до замены: пишем во временную копию, перечитываем, сверяем.
    fs.mkdirSync(path.dirname(updated), { recursive: true });
    const tmp = updated + '.tmp';
    fs.writeFileSync(tmp, buf);
    const stagedSha = sha256File(tmp);
    if (stagedSha !== sha) {
      try { fs.unlinkSync(tmp); } catch (e) { /* ignore */ }
      throw new Error('Файл повреждён при записи (SHA-256 не совпал) — обновление отменено');
    }

    // 4) Нечего обновлять?
    const remoteVersion = parseVersion(html) || stagedSha.slice(0, 8);
    let localSha = null;
    try { localSha = sha256File(currentGameFile); } catch (e) { /* ignore */ }
    if (localSha && localSha === stagedSha) {
      try { fs.unlinkSync(tmp); } catch (e) { /* ignore */ }
      toast(win, 'Уже последняя версия (v' + remoteVersion + ')');
      return;
    }

    // 5) Атомарная замена рабочей копии и перезапуск.
    fs.renameSync(tmp, updated);
    currentGameFile = updated;
    toast(win, 'Обновление установлено (v' + remoteVersion + ') — перезапуск…', 2500);
    await sleep(900);
    await win.loadFile(updated);
  } catch (err) {
    const msg = err && err.message && /попыток|повреждён|не игровую|Таймаут|HTTP|Ошибка|Не удалось/.test(err.message)
      ? err.message
      : describeError(err);
    toast(win, msg, 5500);
  } finally {
    updating = false;
  }
}

// ---------------------------------------------------------------------------
// Мультиплеер (LAN): main-процесс — host-сервер и HTTP-клиент (multiplayer.js).
// Игра в renderer общается через IPC (см. preload.js).
// ---------------------------------------------------------------------------
let mpHost = null;
let mpHostAddr = null;
let mpClient = null;
let mpWin = null;

function friendlyConnectError(err) {
  const m = String((err && err.message) || '');
  if (/Таймаут/.test(m)) return 'Таймаут подключения к хосту — проверьте код и сеть';
  if (/Комната|Сессия|символ|код комнаты/i.test(m)) return m; // сообщения уже по-русски
  if (/ECONNREFUSED|EHOSTUNREACH|ENETUNREACH|ENOTFOUND|EAI_AGAIN|ECONNRESET|hang up|EPIPE/.test(m)) {
    return 'Не удалось подключиться к хосту — проверьте код комнаты и сеть';
  }
  return 'Ошибка подключения: ' + (m || 'неизвестная');
}

async function startHost() {
  if (mpHostAddr) return mpHostAddr;
  let host = new Host({ port: DEFAULT_PORT });
  try {
    mpHostAddr = await host.start();
  } catch (e) {
    // Порт занят (вторая копия игры) — берём случайный.
    host = new Host({ port: 0 });
    mpHostAddr = await host.start();
  }
  mpHost = host;
  return mpHostAddr;
}

async function connectTo(ip, port, name, win, sk) {
  if (mpClient) {
    try { mpClient.close(); } catch (e) { /* ignore */ }
    mpClient = null;
  }
  const client = new Client();
  mpClient = client;
  mpWin = win || mpWin;
  client.onEvent = (ev) => {
    try {
      if (mpWin && !mpWin.isDestroyed()) mpWin.webContents.send('mp:event', ev);
    } catch (e) { /* ignore */ }
  };
  try {
    const r = await client.connect({ ip, port, name, sk });
    client.startPolling();
    return r;
  } catch (err) {
    mpClient = null;
    throw new Error(friendlyConnectError(err));
  }
}

ipcMain.handle('mp:host-start', async () => startHost());

ipcMain.handle('mp:connect-code', async (e, { code, name, sk }) => {
  let addr;
  try {
    addr = decodeCode(String(code || ''));
  } catch (err) {
    throw new Error(err.message || 'Некорректный код комнаты');
  }
  const win = BrowserWindow.fromWebContents(e.sender);
  return connectTo(addr.ip, addr.port, name || 'Игрок', win, sk);
});

ipcMain.on('mp:send', (_e, obj) => {
  if (mpClient) mpClient.send(obj);
});

ipcMain.on('mp:close', () => {
  if (mpClient) {
    try { mpClient.close(); } catch (e) { /* ignore */ }
    mpClient = null;
  }
});

ipcMain.on('mp:host-stop', () => {
  if (mpHost) {
    try { mpHost.stop(); } catch (e) { /* ignore */ }
    mpHost = null;
    mpHostAddr = null;
  }
});

app.on('before-quit', () => {
  if (mpClient) { try { mpClient.close(); } catch (e) { /* ignore */ } }
  if (mpHost) { try { mpHost.stop(); } catch (e) { /* ignore */ } }
});

function createWindow() {
  const win = new BrowserWindow({
    width: 1280,
    height: 720,
    minWidth: 800,
    minHeight: 500,
    backgroundColor: '#05070f',
    show: false,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: false,
      nodeIntegration: false
    }
  });

  // Без меню — игра на весь экран, как в браузере
  Menu.setApplicationMenu(null);

  // Копия из userData (если есть и не устарела) или bundled.
  currentGameFile = chooseGameFile(BUNDLED_GAME, updatedGamePath());

  win.once('ready-to-show', () => win.show());
  win.loadFile(currentGameFile);

  // Перехват перехода по кнопке «Обновить игру» (как WebViewAssetLoader
  // перехватывает /assets/__update в Android).
  win.webContents.on('will-navigate', (event, url) => {
    if (url.startsWith(UPDATE_URL_PREFIX)) {
      event.preventDefault();
      runUpdate(win);
    }
  });

  // F11 — полный экран
  win.webContents.on('before-input-event', (event, input) => {
    if (input.type === 'keyDown' && input.key === 'F11') {
      win.setFullScreen(!win.isFullScreen());
      event.preventDefault();
    }
  });
}

app.whenReady().then(createWindow);
app.on('window-all-closed', () => {
  app.quit();
});
