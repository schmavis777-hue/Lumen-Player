/* Lumen – Android-Brücke
 * Stellt in der WebView dasselbe window.lumen bereit wie preload.js am PC.
 * - Wiedergabe: genau wie am PC im <video>-Element der Oberfläche (Lumen-Engine);
 *   die Kotlin-Medien-Engine (MediaEngine.kt) liefert Dateien direkt oder über FFmpeg
 * - Dateien, Analyse, Ablage: über LumenAndroid (Kotlin)
 * - YouTube & Downloads: die unveränderte yt.js läuft hier im Browser, yt-dlp selbst
 *   startet nativ (youtubedl-android); fs/path/child_process werden nachgebildet
 * Wird von prepare-assets.js vor das Hauptskript der Oberfläche eingefügt. */
(function () {
  'use strict';
  const A = window.LumenAndroid;
  if (!A) return;

  let seq = 0;
  const pend = new Map(), handlers = {};
  window.__lumenReply = (id, json) => {
    const f = pend.get(id); if (!f) return; pend.delete(id);
    let r = null; try { r = JSON.parse(json); } catch (e) {}
    f(r);
  };
  window.__lumenEvt = (name, json) => {
    let d = null; try { d = JSON.parse(json); } catch (e) {}
    (handlers[name] || []).slice().forEach(f => { try { f(d); } catch (e) { console.error(e); } });
  };
  const call = (m, ...a) => new Promise(res => { const id = ++seq; pend.set(id, res); A.call(id, m, JSON.stringify(a)); });
  const on = (n, f) => { (handlers[n] || (handlers[n] = [])).push(f); };
  const pl = (cmd, o) => A.pl(cmd, JSON.stringify(o || {}));

  /* ---------- Nachbildung von Node für yt.js ---------- */
  const CACHE = A.cacheDir();
  const memFs = {
    readFileSync(f) { const v = localStorage.getItem('fs:' + f); if (v == null) throw new Error('ENOENT'); return v; },
    writeFileSync(f, d) { try { localStorage.setItem('fs:' + f, String(d)); } catch (e) {} },
    existsSync(f) { return localStorage.getItem('fs:' + f) != null; },
    mkdirSync() {},
    promises: {
      writeFile(f, d) { memFs.writeFileSync(f, d); return Promise.resolve(); },
      readFile(f) { try { return Promise.resolve(memFs.readFileSync(f)); } catch (e) { return Promise.reject(e); } }
    }
  };
  const pathMod = {
    join: (...a) => a.filter(x => x != null && x !== '').join('/').replace(/\/+/g, '/'),
    dirname: p => String(p).replace(/\/[^/]*$/, '') || '/',
    basename: p => String(p).replace(/^.*\//, ''),
    delimiter: ':', sep: '/'
  };
  const emitter = () => {
    const h = {};
    return { on(n, f) { (h[n] || (h[n] = [])).push(f); return this; }, _emit(n, ...a) { (h[n] || []).forEach(f => { try { f(...a); } catch (e) { console.error(e); } }); } };
  };
  const procs = new Map();
  let pseq = 0;
  on('proc', d => {
    const p = procs.get(d.id); if (!p) return;
    if (d.type === 'out') p.stdout._emit('data', d.data);
    else if (d.type === 'err') p.stderr._emit('data', d.data);
    else if (d.type === 'close') { procs.delete(d.id); p._emit('close', d.data); }
  });
  const txt = s => ({ toString: () => s || '' });
  const childProcess = {
    execFile(bin, args, opts, cb) {
      if (typeof opts === 'function') { cb = opts; opts = {}; }
      const b = String(bin);
      if (/ffmpeg/.test(b)) { cb(null, txt('ffmpeg (youtubedl-android)'), txt('')); return; }
      if (args && args[0] === '--version') { call('ytVersion').then(v => cb(v ? null : { code: 1 }, txt(v), txt(''))); return; }
      call('ytExec', args).then(r => {
        r = r || { code: 1, out: '', err: 'ERROR: keine Antwort' };
        cb(r.code ? { code: r.code } : null, txt(r.out), txt(r.err));
      });
    },
    spawn(bin, args) {
      const id = 'p' + (++pseq), p = emitter();
      p.pid = id; p.stdout = emitter(); p.stderr = emitter();
      p.kill = () => A.kill(id);
      procs.set(id, p);
      setTimeout(() => A.spawn(id, JSON.stringify(args)), 0);
      return p;
    }
  };
  const req = n => ({ fs: memFs, path: pathMod, child_process: childProcess, http: {} })[n] || {};
  const proc = { env: {}, platform: 'android' };
  const createYT = (function () {
    const module = { exports: {} };
    (function (module, exports, require, process) {
      /*__YTJS__*/
    })(module, module.exports, req, proc);
    return module.exports;
  })();

  let SETS = {};
  const ytSettings = { get: () => Object.assign({}, SETS, { videoDir: CACHE + '/dl/video', audioDir: CACHE + '/dl/audio' }) };
  const dlH = [], dlRmH = [];
  const yt = createYT({
    ytdlp: 'yt-dlp', deno: null, ffmpegDir: 'android',
    media: { ready: Promise.resolve(), registerRemote: o => A.registerRemote(JSON.stringify(o)) },
    dataDir: 'lumen', settings: ytSettings,
    notify: (c, d) => { if (c === 'dl-update') dlH.forEach(f => f(d)); if (c === 'dl-remove') dlRmH.forEach(f => f(d)); },
    log: m => A.log(String(m)),
    hooks: {
      afterDone: j => call('publish', j.files || [], j.kind, j.dir).then(r => { if (!r) throw new Error('Mediathek nicht erreichbar'); return r; }),
      streamTest: s => call('testRemote', s)
    }
  });
  call('settingsGet').then(s => { if (s) SETS = s; });

  // Bildgrösse für Bild im Bild und Querformat im Vollbild
  const dims = () => { const el = document.getElementById('v'); return { w: (el && el.videoWidth) || 0, h: (el && el.videoHeight) || 0 }; };
  // Sobald die Bildgrösse feststeht, an Android melden (Bild im Bild, Vollbild quer)
  document.addEventListener('DOMContentLoaded', () => {
    const el = document.getElementById('v');
    if (el) ['loadedmetadata', 'resize'].forEach(e => el.addEventListener(e, () => pl('size', dims())));
  });
  const b64 = buf => { const u = new Uint8Array(buf); let s = ''; for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode.apply(null, u.subarray(i, i + 0x8000)); return btoa(s); };

  /* ---------- window.lumen für die Oberfläche ---------- */
  window.lumen = {
    native: true, android: true, platform: 'android',
    openFiles: () => call('pickFiles'),
    openFolder: () => call('pickFolder'),
    openSub: () => call('pickSub'),
    expand: p => call('expand', p || []),
    pathFor: () => '',
    prepare: p => call('prepare', p),
    extractSub: (p, i) => call('extractSub', p, i),
    readSub: p => call('readSub', p),
    saveSnap: (name, buf) => call('saveSnap', name, b64(buf)),
    showItem: () => call('toast', (document.documentElement.lang === 'en' ? 'Saved in ' : 'Gespeichert in ') + 'Movies / Music › Lumen Player'),
    openPath: p => call('toast', p || ''),
    openExternal: u => call('openExternal', u),
    engine: () => call('engine'),
    playing: onoff => pl('keepOn', Object.assign({ on: !!onoff }, dims())),
    onOpen: cb => on('open-paths', cb),
    ready: () => call('ready'),
    // YouTube (yt.js läuft hier, yt-dlp nativ)
    ytSearch: (q, n) => yt.search(q, n),
    ytResolve: u => yt.resolve(u),
    ytChannel: (u, tab, n) => yt.channel(u, tab, n),
    ytPlaylist: (u, n) => yt.playlist(u, n),
    ytDiag: () => yt.diagnose(),
    ytInfo: (u, q) => yt.info(u, q),
    ytText: u => call('httpText', u),
    ytVersion: () => call('ytVersion'),
    ytUpdate: () => call('ytUpdate'),
    openLog: () => call('readLog').then(t => { const o = document.getElementById('diagOut'); if (o) o.textContent = t || ''; }),
    // Downloads
    dlAdd: o => Promise.resolve(yt.add(o)),
    dlCancel: id => Promise.resolve(yt.cancel(id)),
    dlRetry: id => Promise.resolve(yt.retry(id)),
    dlRemove: id => Promise.resolve(yt.remove(id)),
    dlClear: () => Promise.resolve(yt.clearDone()),
    dlList: () => Promise.resolve(yt.list()),
    onDl: cb => dlH.push(cb),
    onDlRemove: cb => dlRmH.push(cb),
    getSettings: () => call('settingsGet').then(s => { if (s) SETS = s; return s; }),
    setSettings: p => call('settingsSet', p).then(s => { if (s) SETS = s; return s; }),
    pickDir: () => call('settingsGet'),
    // Discs gibt es am Handy nicht
    discList: () => Promise.resolve([]), discScan: () => Promise.resolve([]), discEject: () => Promise.resolve(false),
    onDisc: () => {}, onDiscRemoved: () => {},
    // nur Android
    fullscreen: onoff => pl('fullscreen', Object.assign({ on: !!onoff }, dims())),
    pip: () => pl('pip', dims()),
    theme: c => pl('theme', { color: c }),
    onShare: cb => on('share-url', cb),
    onPip: cb => on('pip', cb),
    // Bibliothek, Sperrbildschirm, Standard-App (nur Handy)
    library: ask => call('library', !!ask),
    defaultApps: () => call('defaultApps'),
    session: st => pl('session', st),
    sessionStop: () => pl('sessionStop'),
    onMediaKey: cb => on('media-key', cb)
  };
})();
