/* Lumen – Android-Brücke
 * Stellt in der WebView dasselbe window.lumen bereit wie preload.js am PC.
 * - Dateien, Analyse, Wiedergabe, Ablage: über LumenAndroid (Kotlin, libVLC)
 * - YouTube & Downloads: die unveränderte yt.js läuft hier im Browser, yt-dlp selbst
 *   startet nativ (youtubedl-android); fs/path/child_process werden nachgebildet
 * - das <video>-Element wird durch ein virtuelles Element ersetzt, das VLC steuert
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
    media: { ready: Promise.resolve(), registerRemote: o => 'lumen-remote:' + A.registerRemote(JSON.stringify(o)) },
    dataDir: 'lumen', settings: ytSettings,
    notify: (c, d) => { if (c === 'dl-update') dlH.forEach(f => f(d)); if (c === 'dl-remove') dlRmH.forEach(f => f(d)); },
    log: m => A.log(String(m)),
    hooks: {
      afterDone: j => call('publish', j.files || [], j.kind, j.dir).then(r => { if (!r) throw new Error('Mediathek nicht erreichbar'); return r; }),
      streamTest: s => call('testRemote', s)
    }
  });
  call('settingsGet').then(s => { if (s) SETS = s; });

  /* ---------- Virtuelles Video-Element (steuert libVLC) ---------- */
  class NativeVideo extends EventTarget {
    constructor(el) {
      super();
      this.el = el; this._src = ''; this.paused = true; this._t = 0; this._len = NaN;
      this.videoWidth = 0; this.videoHeight = 0; this._vol = 1; this._muted = false; this._rate = 1;
      this.defaultPlaybackRate = 1; this.error = null; this.poster = ''; this.style = {}; this.crossOrigin = '';
      this.preservesPitch = true; this.readyState = 0;
      this.buffered = { length: 0, start: () => 0, end: () => 0 };
      on('pl', d => this._ev(d || {}));
    }
    _emit(t) { this.dispatchEvent(new Event(t)); }
    getAttribute(n) { return n === 'src' ? (this._src || null) : null; }
    setAttribute(n, v) { if (n === 'src') this.src = v; }
    removeAttribute(n) {
      if (n !== 'src') return;
      this._src = ''; this.paused = true; this._t = 0; this._len = NaN; this.videoWidth = this.videoHeight = 0; this.readyState = 0;
      pl('stop');
    }
    load() {}
    get src() { return this._src; }
    set src(u) {
      this._src = u; this.error = null; this.paused = true; this._t = 0; this._len = NaN;
      this.videoWidth = this.videoHeight = 0; this.readyState = 0;
      pl('load', { url: u }); pl('rate', { r: this._rate });
      this._emit('emptied'); this._emit('loadstart');
    }
    play() { if (this._src) pl('play'); return Promise.resolve(); }
    pause() { pl('pause'); }
    get currentTime() { return this._t; }
    set currentTime(t) { this._t = Math.max(0, +t || 0); pl('seek', { t: this._t }); this._emit('seeking'); this._emit('timeupdate'); }
    get duration() { return this._len; }
    get volume() { return this._vol; }
    set volume(x) { this._vol = x; this._emit('volumechange'); }      // Lautstärke kommt über audioFx
    get muted() { return this._muted; }
    set muted(m) { this._muted = !!m; }
    get playbackRate() { return this._rate; }
    set playbackRate(r) { this._rate = +r || 1; pl('rate', { r: this._rate }); this._emit('ratechange'); }
    requestPictureInPicture() { pl('pip'); return Promise.resolve(); }
    getVideoPlaybackQuality() { return null; }
    _ev(d) {
      switch (d.type) {
        case 'opening': this._emit('waiting'); break;
        case 'meta':
          if (d.len > 0) this._len = d.len / 1000;
          this.videoWidth = d.w || 0; this.videoHeight = d.h || 0; this.readyState = 4;
          this.buffered = { length: 1, start: () => 0, end: () => this._t + 10 };
          this._emit('loadedmetadata'); this._emit('loadeddata'); this._emit('canplay');
          break;
        case 'playing': this.paused = false; this._emit('play'); this._emit('playing'); break;
        case 'paused': this.paused = true; this._emit('pause'); break;
        case 'buffering': this._emit(d.p < 100 ? 'waiting' : 'playing'); break;
        case 'time':
          this._t = (d.t || 0) / 1000; if (d.len > 0) this._len = d.len / 1000;
          this._emit('timeupdate'); this._emit('progress');
          break;
        case 'ended': this.paused = true; this._emit('pause'); this._emit('ended'); break;
        case 'error': this.paused = true; this.error = { code: 4 }; this._emit('error'); break;
      }
    }
  }

  /* ---------- window.lumen für die Oberfläche ---------- */
  window.lumen = {
    native: true, android: true, platform: 'android',
    openFiles: () => call('pickFiles'),
    openFolder: () => call('pickFolder'),
    openSub: () => call('pickSub'),
    expand: p => call('expand', p || []),
    pathFor: () => '',
    prepare: p => call('prepare', p),
    extractSub: () => Promise.resolve(null),
    readSub: () => Promise.resolve(null),
    saveSnap: () => Promise.resolve(null),
    snapshot: name => call('snapshot', name),
    showItem: () => call('toast', (document.documentElement.lang === 'en' ? 'Saved in ' : 'Gespeichert in ') + 'Movies / Music › Lumen Player'),
    openPath: p => call('toast', p || ''),
    openExternal: u => call('openExternal', u),
    engine: () => call('engine'),
    playing: onoff => pl('keepOn', { on: !!onoff }),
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
    createVideo: el => new NativeVideo(el),
    audioFx: o => pl('fx', o),
    picFx: o => pl('fit', { fit: o.fit }),
    track: (kind, id) => pl('track', { kind, id }),
    rect: o => pl('rect', o),
    fullscreen: onoff => pl('fullscreen', { on: !!onoff }),
    pip: () => pl('pip'),
    theme: c => pl('theme', { color: c }),
    onShare: cb => on('share-url', cb),
    onPip: cb => on('pip', cb)
  };
})();
