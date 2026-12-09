'use strict';
const { app, BrowserWindow, ipcMain, dialog, nativeTheme, shell, Menu, powerSaveBlocker, net } = require('electron');
const path = require('path');
const fs = require('fs');

/* ---------- Werkzeuge finden ----------
 * 1. im fertigen Programm: resources/tools  2. Projektordner tools/  3. alter Ordner ffmpeg/
 * 4. npm-Pakete (nur Entwicklung)  5. Systempfad */
const EXE = process.platform === 'win32' ? '.exe' : '';
const unpacked = p => p && p.replace(/app\.asar(?=[\\/])/, 'app.asar.unpacked');
const isFile = p => { try { return fs.statSync(p).isFile(); } catch (e) { return false; } };
function findBin(name, fromPkg) {
  const c = [];
  for (const dir of ['tools', 'ffmpeg']) {
    if (process.resourcesPath) c.push(path.join(process.resourcesPath, dir, name + EXE));
    c.push(path.join(__dirname, dir, name + EXE));
  }
  if (fromPkg) try { const p = unpacked(fromPkg()); if (p) c.push(p); } catch (e) {}
  return c.find(isFile) || null;
}
const ffmpegPath = findBin('ffmpeg', () => require('ffmpeg-static'));
const ffprobePath = findBin('ffprobe', () => require('@ffprobe-installer/ffprobe').path);
const denoPath = findBin('deno');

// yt-dlp wird ins Benutzerverzeichnis kopiert, damit es sich selbst aktualisieren kann
function ytdlpPath() {
  const src = findBin('yt-dlp');
  const dir = path.join(app.getPath('userData'), 'bin'), dst = path.join(dir, 'yt-dlp' + EXE);
  try {
    if (src) {
      const ss = fs.statSync(src);
      let copy = !isFile(dst);
      if (!copy) { const ds = fs.statSync(dst); copy = ss.mtimeMs > ds.mtimeMs + 1000 && ss.size !== ds.size; }
      if (copy) { fs.mkdirSync(dir, { recursive: true }); fs.copyFileSync(src, dst); if (!EXE) fs.chmodSync(dst, 0o755); }
    }
    if (isFile(dst)) return dst;
  } catch (e) {}
  return src;
}

// Protokoll für die Fehlersuche: %APPDATA%\Lumen Player\lumen.log
const logFile = () => path.join(app.getPath('userData'), 'lumen.log');
function log(msg) {
  try {
    const f = logFile(), st = fs.statSync(f, { throwIfNoEntry: false });
    if (st && st.size > 2e6) fs.renameSync(f, f + '.1');
    fs.appendFileSync(f, new Date().toISOString() + ' ' + String(msg).slice(0, 4000) + '\n');
  } catch (e) {}
}

// YouTube-Daten über Chromiums Netzwerk laden: nutzt die Zertifikate und den Proxy von Windows
// (wichtig, wenn ein Virenscanner HTTPS prüft). Rückfall: Node-fetch.
const sysFetch = async (url, opts) => {
  try { return await net.fetch(url, opts); }
  catch (e) { if (opts && opts.signal && opts.signal.aborted) throw e; return fetch(url, opts); }
};
const media = require('./media')({ ffmpeg: ffmpegPath || 'ffmpeg', ffprobe: ffprobePath || 'ffprobe', log, fetch: sysFetch });

/* ---------- Einstellungen ---------- */
let settingsFile = null, S = null;
const settings = {
  defaults() {
    return {
      videoDir: path.join(app.getPath('videos'), 'Lumen Player'),
      audioDir: path.join(app.getPath('music'), 'Lumen Player'),
      byChannel: true, videoQuality: '1080', videoFormat: 'mp4', audioFormat: 'mp3',
      embedSubs: false, parallel: 2, watchQuality: '1080', lang: 'de', cookiesBrowser: ''
    };
  },
  get() {
    if (!S) {
      settingsFile = path.join(app.getPath('userData'), 'settings.json');
      S = this.defaults();
      try { Object.assign(S, JSON.parse(fs.readFileSync(settingsFile, 'utf8'))); } catch (e) {}
    }
    return S;
  },
  set(p) {
    const cur = this.get(), d = this.defaults();
    for (const k of Object.keys(d)) if (p && k in p && typeof p[k] === typeof d[k]) cur[k] = p[k];
    try { fs.writeFileSync(settingsFile, JSON.stringify(cur, null, 2)); } catch (e) {}
    return cur;
  }
};

let win = null, rendererReady = false, pending = [], psb = null, yt = null, disc = null;
const send = (ch, data) => { if (win && !win.isDestroyed()) win.webContents.send(ch, data); };

const argPaths = argv => argv.slice(app.isPackaged ? 1 : 2).filter(a => a && !a.startsWith('-') && fs.existsSync(a));
async function sendPaths(paths) {
  if (!paths.length) return;
  if (!win || !rendererReady) { pending.push(...paths); return; }
  const list = await media.expand(paths);
  if (list.length) send('open-paths', list);
}

if (!app.requestSingleInstanceLock()) { app.quit(); }
else app.on('second-instance', (e, argv) => {
  if (win) { if (win.isMinimized()) win.restore(); win.focus(); }
  sendPaths(argPaths(argv));
});
app.on('open-file', (e, p) => { e.preventDefault(); sendPaths([p]); });
pending.push(...argPaths(process.argv));

const theme = () => {
  const dark = nativeTheme.shouldUseDarkColors;
  return { color: dark ? '#09090b' : '#e9e8e4', symbolColor: dark ? '#f1efea' : '#141416', height: 52 };
};

function createWindow() {
  const mac = process.platform === 'darwin';
  win = new BrowserWindow({
    width: 1380, height: 880, minWidth: 780, minHeight: 540,
    backgroundColor: theme().color, title: 'Lumen Player', show: false,
    icon: path.join(__dirname, 'build', 'icon.png'),
    titleBarStyle: 'hidden',
    ...(mac ? { trafficLightPosition: { x: 18, y: 18 } } : { titleBarOverlay: theme() }),
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true, nodeIntegration: false, sandbox: true,
      autoplayPolicy: 'no-user-gesture-required', spellcheck: false
    }
  });
  win.loadFile(path.join(__dirname, 'app', 'index.html'));
  win.once('ready-to-show', () => win.show());
  win.webContents.setWindowOpenHandler(({ url }) => { if (/^https:\/\//.test(url)) shell.openExternal(url); return { action: 'deny' }; });
  win.webContents.on('will-navigate', e => e.preventDefault());
  win.on('closed', () => { win = null; rendererReady = false; });
  nativeTheme.on('updated', () => { if (win && !mac && win.setTitleBarOverlay) win.setTitleBarOverlay(theme()); });
}

const L = (de, en) => (S && S.lang === 'en') ? en : de;
const MEDIA_FILTER = () => [
  { name: L('Video und Audio', 'Video and audio'), extensions: media.MEDIA_EXT },
  { name: L('Untertitel', 'Subtitles'), extensions: media.SUB_EXT },
  { name: L('Alle Dateien', 'All files'), extensions: ['*'] }
];

/* ---------- Lokale Wiedergabe ---------- */
ipcMain.on('renderer-ready', () => {
  rendererReady = true; const p = pending; pending = []; sendPaths(p);
  if (disc) { for (const d of disc.list()) send('disc', Object.assign({}, d, { initial: true })); disc.start(); }
});
ipcMain.handle('disc-list', () => disc ? disc.list() : []);
ipcMain.handle('disc-scan', async () => { if (disc) await disc.scan(); return disc ? disc.list() : []; });
ipcMain.handle('disc-eject', (e, root) => disc ? disc.eject(String(root || '')) : false);
ipcMain.handle('open-files', async () => {
  const r = await dialog.showOpenDialog(win, { title: L('Medien öffnen', 'Open media'), properties: ['openFile', 'multiSelections'], filters: MEDIA_FILTER() });
  return r.canceled ? [] : media.expand(r.filePaths);
});
ipcMain.handle('open-folder', async () => {
  const r = await dialog.showOpenDialog(win, { title: L('Ordner öffnen', 'Open folder'), properties: ['openDirectory', 'multiSelections'] });
  return r.canceled ? [] : media.expand(r.filePaths);
});
ipcMain.handle('open-sub', async () => {
  const r = await dialog.showOpenDialog(win, { title: L('Untertitel laden', 'Load subtitles'), properties: ['openFile'], filters: [{ name: L('Untertitel', 'Subtitles'), extensions: media.SUB_EXT }] });
  return r.canceled ? null : media.readSub(r.filePaths[0]);
});
ipcMain.handle('expand', (e, paths) => media.expand((paths || []).filter(p => typeof p === 'string' && p)));
ipcMain.handle('prepare', (e, p) => media.prepare(p));
ipcMain.handle('extract-sub', (e, p, i) => media.extractSub(p, i));
ipcMain.handle('read-sub', (e, p) => media.readSub(p));
ipcMain.handle('save-snap', async (e, name, data) => {
  try {
    const dir = path.join(app.getPath('pictures'), 'Lumen Player');
    await fs.promises.mkdir(dir, { recursive: true });
    const file = path.join(dir, String(name).replace(/[\\/:*?"<>|]/g, '_'));
    await fs.promises.writeFile(file, Buffer.from(data));
    return file;
  } catch (err) { return null; }
});
ipcMain.handle('show-item', (e, p) => { if (p && fs.existsSync(p)) shell.showItemInFolder(p); });
ipcMain.handle('open-path', async (e, p) => { if (p) { await fs.promises.mkdir(p, { recursive: true }).catch(() => {}); return shell.openPath(p); } });
ipcMain.handle('open-external', (e, u) => { if (/^https:\/\//.test(u || '')) shell.openExternal(u); });
ipcMain.handle('engine', async () => ({
  ffmpeg: !!ffmpegPath, ytdlp: !!(yt && ytBin), deno: !!denoPath, version: app.getVersion()
}));
ipcMain.on('playing', (e, on) => {
  if (on && psb == null) psb = powerSaveBlocker.start('prevent-display-sleep');
  if (!on && psb != null) { powerSaveBlocker.stop(psb); psb = null; }
});

/* ---------- YouTube & Downloads ---------- */
let ytBin = null;
ipcMain.handle('yt-search', (e, q, n) => yt.search(String(q || '').slice(0, 200), +n || 24));
ipcMain.handle('yt-resolve', (e, u) => yt.resolve(String(u || '')));
ipcMain.handle('yt-info', (e, u, q) => yt.info(String(u || ''), q));
ipcMain.handle('yt-text', async (e, u) => {
  if (!/^https:\/\//.test(u || '')) return null;
  try { const r = await net.fetch(u); return r.ok ? await r.text() : null; } catch (err) { return null; }
});
ipcMain.handle('yt-channel', (e, u, tab, n) => yt.channel(String(u || ''), ['videos', 'shorts', 'streams', 'playlists'].includes(tab) ? tab : 'videos', +n || 30));
ipcMain.handle('yt-playlist', (e, u, n) => yt.playlist(String(u || ''), +n || 200));
ipcMain.handle('yt-diag', () => yt.diagnose());
ipcMain.handle('open-log', () => { if (!fs.existsSync(logFile())) log('Protokoll angelegt'); return shell.openPath(logFile()); });
ipcMain.handle('yt-version', () => yt.version());
ipcMain.handle('yt-update', () => yt.update());
ipcMain.handle('dl-add', (e, o) => yt.add(o || {}));
ipcMain.handle('dl-cancel', (e, id) => yt.cancel(id));
ipcMain.handle('dl-retry', (e, id) => yt.retry(id));
ipcMain.handle('dl-retry-login', () => yt.retryLogin());
ipcMain.handle('dl-remove', (e, id) => yt.remove(id));
ipcMain.handle('dl-clear', () => yt.clearDone());
ipcMain.handle('dl-list', () => yt.list());
ipcMain.handle('settings-get', () => settings.get());
ipcMain.handle('settings-set', (e, p) => settings.set(p));
ipcMain.handle('pick-dir', async (e, kind) => {
  const s = settings.get(), key = kind === 'audio' ? 'audioDir' : 'videoDir';
  const r = await dialog.showOpenDialog(win, { title: kind === 'audio' ? L('Ordner für Musik wählen', 'Choose music folder') : L('Ordner für Videos wählen', 'Choose video folder'), defaultPath: s[key], properties: ['openDirectory', 'createDirectory'] });
  if (r.canceled || !r.filePaths[0]) return s;
  return settings.set({ [key]: r.filePaths[0] });
});

/* ---------- YouTube-Anmeldung ----------
   Ein eigenes Fenster (eigener, dauerhafter Speicher) zeigt die normale Google-Anmeldung.
   Danach werden die YouTube-Cookies als cookies.txt für yt-dlp gespeichert – nur auf
   diesem PC, und yt-dlp schickt sie nur an YouTube. */
const cookieFile = () => path.join(app.getPath('userData'), 'youtube-cookies.txt');
const loginSession = () => require('electron').session.fromPartition('persist:youtube-login');
const chromeUA = () => loginSession().getUserAgent().replace(/\s(Electron|lumen-player|Lumen Player)\/\S+/gi, '');
async function exportCookies() {
  const all = await loginSession().cookies.get({});
  const list = all.filter(c => /(^|\.)(youtube\.com|google\.com)$/i.test(c.domain.replace(/^\./, '')));
  const loggedIn = list.some(c => /youtube\.com$/i.test(c.domain) && /^(LOGIN_INFO|SAPISID|__Secure-3PAPISID)$/.test(c.name));
  if (!loggedIn) return false;
  const lines = ['# Netscape HTTP Cookie File', '# Von Lumen Player gespeichert – nur fuer yt-dlp/YouTube', ''];
  for (const c of list) {
    const dom = (c.hostOnly ? '' : (c.domain.startsWith('.') ? '' : '.')) + c.domain;
    lines.push([(c.httpOnly ? '#HttpOnly_' : '') + dom, dom.startsWith('.') ? 'TRUE' : 'FALSE', c.path || '/', c.secure ? 'TRUE' : 'FALSE',
      String(Math.floor(c.expirationDate || 0)), c.name, c.value].join('\t'));
  }
  fs.writeFileSync(cookieFile(), lines.join('\n') + '\n', { mode: 0o600 });
  return true;
}
function loginStatus() {
  let file = false;
  try { file = /\tLOGIN_INFO\t|\tSAPISID\t/.test(fs.readFileSync(cookieFile(), 'utf8')); } catch (e) {}
  return { loggedIn: file, browser: settings.get().cookiesBrowser || '' };
}
let loginWin = null;
ipcMain.handle('yt-login', () => new Promise(resolve => {
  if (loginWin) { loginWin.focus(); return resolve(loginStatus()); }
  loginWin = new BrowserWindow({
    width: 520, height: 720, parent: win, title: L('Bei YouTube anmelden', 'Sign in to YouTube'), autoHideMenuBar: true,
    backgroundColor: '#ffffff', webPreferences: { partition: 'persist:youtube-login', contextIsolation: true, sandbox: true }
  });
  loginWin.webContents.setUserAgent(chromeUA());
  loginWin.webContents.setWindowOpenHandler(({ url }) => { loginWin.loadURL(url); return { action: 'deny' }; });
  let done = false;
  const check = async () => {
    if (done || !loginWin) return;
    try {
      const u = new URL(loginWin.webContents.getURL());
      if (/(^|\.)youtube\.com$/.test(u.hostname) && await exportCookies()) {
        done = true; log('[login] YouTube-Anmeldung gespeichert');
        setTimeout(() => { if (loginWin) loginWin.close(); }, 1200);
      }
    } catch (e) {}
  };
  loginWin.webContents.on('did-navigate', check);
  loginWin.webContents.on('did-navigate-in-page', check);
  loginWin.webContents.on('did-finish-load', check);
  loginWin.on('closed', async () => {
    loginWin = null;
    try { await exportCookies(); } catch (e) {}
    const st = loginStatus();
    if (st.loggedIn) st.retried = yt ? yt.retryLogin() : 0;
    resolve(st);
  });
  loginWin.loadURL('https://accounts.google.com/ServiceLogin?service=youtube&passive=true&hl=' + (settings.get().lang === 'en' ? 'en' : 'de') +
    '&continue=' + encodeURIComponent('https://www.youtube.com/signin?action_handle_signin=true&next=%2F'));
}));
ipcMain.handle('yt-login-status', () => loginStatus());
ipcMain.handle('yt-logout', async () => {
  try { fs.unlinkSync(cookieFile()); } catch (e) {}
  try { await loginSession().clearStorageData(); } catch (e) {}
  log('[login] YouTube-Anmeldung entfernt');
  return loginStatus();
});

app.whenReady().then(() => {
  Menu.setApplicationMenu(null);
  settings.get();
  ytBin = ytdlpPath();
  yt = require('./yt')({
    ytdlp: ytBin, deno: denoPath, ffmpegDir: ffmpegPath ? path.dirname(ffmpegPath) : null,
    media, dataDir: app.getPath('userData'), settings, notify: send, log,
    cookies: () => ({ browser: settings.get().cookiesBrowser || '', file: cookieFile() })
  });
  disc = require('./disc')({ notify: send, log });
  log(`[start] Lumen ${app.getVersion()} · ffmpeg=${ffmpegPath || '-'} · yt-dlp=${ytBin || '-'} · deno=${denoPath || '-'}`);
  createWindow();
  app.on('activate', () => { if (!BrowserWindow.getAllWindows().length) createWindow(); });
});
app.on('window-all-closed', () => { if (process.platform !== 'darwin') app.quit(); });
app.on('will-quit', () => { if (yt) yt.stopAll(); if (disc) disc.stop(); media.close(); });
