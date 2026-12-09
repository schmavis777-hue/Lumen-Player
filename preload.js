'use strict';
const { contextBridge, ipcRenderer, webUtils } = require('electron');
const inv = (ch, ...a) => ipcRenderer.invoke(ch, ...a);

contextBridge.exposeInMainWorld('lumen', {
  native: true,
  platform: process.platform,
  // lokale Wiedergabe
  openFiles: () => inv('open-files'),
  openFolder: () => inv('open-folder'),
  openSub: () => inv('open-sub'),
  expand: paths => inv('expand', paths),
  pathFor: f => { try { return webUtils.getPathForFile(f); } catch (e) { return ''; } },
  prepare: p => inv('prepare', p),
  extractSub: (p, i) => inv('extract-sub', p, i),
  readSub: p => inv('read-sub', p),
  saveSnap: (name, buf) => inv('save-snap', name, buf),
  showItem: p => inv('show-item', p),
  openPath: p => inv('open-path', p),
  openExternal: u => inv('open-external', u),
  engine: () => inv('engine'),
  playing: on => ipcRenderer.send('playing', !!on),
  onOpen: cb => ipcRenderer.on('open-paths', (e, list) => cb(list)),
  ready: () => ipcRenderer.send('renderer-ready'),
  // Discs (DVD, Blu-ray, Daten-Disc, Audio-CD)
  discList: () => inv('disc-list'),
  discScan: () => inv('disc-scan'),
  discEject: root => inv('disc-eject', root),
  onDisc: cb => ipcRenderer.on('disc', (e, d) => cb(d)),
  onDiscRemoved: cb => ipcRenderer.on('disc-removed', (e, root) => cb(root)),
  // YouTube
  ytSearch: (q, n) => inv('yt-search', q, n),
  ytResolve: u => inv('yt-resolve', u),
  ytInfo: (u, q) => inv('yt-info', u, q),
  ytText: u => inv('yt-text', u),
  ytChannel: (u, tab, n) => inv('yt-channel', u, tab, n),
  ytPlaylist: (u, n) => inv('yt-playlist', u, n),
  ytDiag: () => inv('yt-diag'),
  openLog: () => inv('open-log'),
  ytVersion: () => inv('yt-version'),
  ytUpdate: () => inv('yt-update'),
  ytLogin: () => inv('yt-login'),
  ytLogout: () => inv('yt-logout'),
  ytLoginStatus: () => inv('yt-login-status'),
  dlRetryLogin: () => inv('dl-retry-login'),
  // Downloads
  dlAdd: o => inv('dl-add', o),
  dlCancel: id => inv('dl-cancel', id),
  dlRetry: id => inv('dl-retry', id),
  dlRemove: id => inv('dl-remove', id),
  dlClear: () => inv('dl-clear'),
  dlList: () => inv('dl-list'),
  onDl: cb => ipcRenderer.on('dl-update', (e, j) => cb(j)),
  onDlRemove: cb => ipcRenderer.on('dl-remove', (e, id) => cb(id)),
  getSettings: () => inv('settings-get'),
  setSettings: p => inv('settings-set', p),
  pickDir: kind => inv('pick-dir', kind)
});
