'use strict';
/*
 * Lumen YouTube-Engine (yt-dlp + Deno + FFmpeg)
 * - Suche, Videos, Playlists und Kanäle auflösen
 * - HD-Wiedergabe: yt-dlp liefert die Stream-Adressen, FFmpeg setzt Bild + Ton
 *   ohne Neukodierung zu einem abspielbaren Stream zusammen (über media.js)
 * - Download-Warteschlange mit Fortschritt, Ordnerregeln und Verlauf
 */
const fs = require('fs');
const path = require('path');
const { spawn, execFile } = require('child_process');

const ENV = { ...process.env, PYTHONUTF8: '1', PYTHONIOENCODING: 'utf-8' };
const isId = s => /^[\w-]{11}$/.test(s || '');
const hdr = h => h ? Object.entries(h).map(([k, v]) => `${k}: ${v}`).join('\r\n') + '\r\n' : '';
const thumbOf = id => `https://i.ytimg.com/vi/${id}/mqdefault.jpg`;
const fixUrl = u => !u ? '' : u.startsWith('//') ? 'https:' + u : u;
const bestThumb = (list, pred) => { const t = (list || []).filter(x => x && x.url && (!pred || pred(x))); t.sort((a, b) => (b.width || 0) - (a.width || 0)); return t[0] ? fixUrl(t[0].url) : ''; };

module.exports = function createYT({ ytdlp, deno, ffmpegDir, media, dataDir, settings, notify, log = () => {}, hooks = {}, cookies = null }) {
  const jobs = new Map();
  let jobSeq = 0;
  const histFile = path.join(dataDir, 'downloads.json');

  // Virenscanner/Firmen-Proxy mit eigenem HTTPS-Zertifikat: yt-dlp bringt eine eigene
  // Zertifikatsliste mit und kennt es nicht ("CERTIFICATE_VERIFY_FAILED"). Dann auf die
  // Zertifikate des Systems umschalten – wie der Browser.
  let systemCerts = false;
  const CERT_ERR = /CERTIFICATE_VERIFY_FAILED|certificate verify failed|self[- ]signed certificate/i;
  // YouTube-Anmeldung (gegen "Sign in to confirm you're not a bot"): Cookies aus Lumens
  // Anmeldefenster oder aus einem Browser. Jeder Lauf bekommt eine eigene Kopie der
  // Cookie-Datei, weil yt-dlp sie am Ende neu schreibt (parallele Downloads).
  let ckSeq = 0;
  const cookieArgs = () => {
    const c = typeof cookies === 'function' ? cookies() : null;
    if (!c) return [];
    if (c.browser) return ['--cookies-from-browser', c.browser];
    if (c.file && fs.existsSync(c.file)) {
      const tmp = path.join(require('os').tmpdir(), `lumen-ck-${process.pid}-${++ckSeq}.txt`);
      try { fs.copyFileSync(c.file, tmp); setTimeout(() => fs.unlink(tmp, () => {}), 10 * 60 * 1000).unref?.(); return ['--cookies', tmp]; }
      catch (e) { return ['--cookies', c.file]; }
    }
    return [];
  };
  const common = () => [
    '--ignore-config', '--no-color',
    ...(systemCerts ? ['--compat-options', 'no-certifi'] : []),
    ...cookieArgs(),
    ...(deno ? ['--js-runtimes', 'deno:' + deno] : []),
    ...(ffmpegDir ? ['--ffmpeg-location', ffmpegDir] : [])
  ];

  async function run(args, timeout = 90000) {
    const r = await run1(args, timeout);
    if (r.code !== 0 && !systemCerts && CERT_ERR.test(r.err)) {
      systemCerts = true;
      log('[yt-dlp] Zertifikat wird nicht erkannt (Virenscanner/Proxy?) – nutze ab jetzt die Zertifikate des Systems');
      return run1(['--compat-options', 'no-certifi', ...args], timeout);
    }
    return r;
  }
  function run1(args, timeout) {
    return new Promise(res => {
      if (!ytdlp) return res({ code: -1, out: '', err: 'yt-dlp fehlt' });
      execFile(ytdlp, args, { env: ENV, windowsHide: true, maxBuffer: 128e6, timeout, encoding: 'buffer' }, (e, out, err) => {
        res({ code: e ? (e.code || 1) : 0, out: out ? out.toString('utf8') : '', err: err ? err.toString('utf8') : '' });
      });
    });
  }
  const LOGIN_MSG = 'YouTube verlangt eine Anmeldung (Bot-Schutz). Unter Downloads › YouTube-Anmeldung einmal „Bei YouTube anmelden“ – danach geht es weiter.';
  const lastErr = s => {
    if (/Sign in to confirm|not a bot|--cookies-from-browser or --cookies/i.test(String(s || ''))) return LOGIN_MSG;
    if (/could not (find|copy|decrypt).*cookie|cookies? database|Failed to decrypt with DPAPI|app.bound/i.test(String(s || ''))) return 'Die Anmeldung aus dem Browser konnte nicht gelesen werden. Browser ganz schliessen oder lieber „Bei YouTube anmelden“ in Lumen verwenden.';
    const l = String(s || '').split(/\r?\n/).filter(x => /ERROR/.test(x)).pop() || String(s || '').trim().split(/\r?\n/).pop() || 'Unbekannter Fehler';
    return l.replace(/^ERROR:\s*(\[[^\]]+\]\s*)?(\w{11}:\s*)?/, '').slice(0, 300);
  };
  async function json(args, timeout) {
    const r = await run(args, timeout);
    if (r.code !== 0 && !r.out.trim()) { log('[yt-dlp] ' + args.slice(-1)[0] + ' → ' + r.err.trim().split(/\r?\n/).slice(-4).join(' | ')); return { error: lastErr(r.err) }; }
    if (/WARNING/.test(r.err)) log('[yt-dlp] ' + args.slice(-1)[0] + ' ⚠ ' + r.err.trim().split(/\r?\n/).filter(x => /WARNING/.test(x)).slice(-3).join(' | '));
    try { return JSON.parse(r.out); } catch (e) { return { error: lastErr(r.err) || 'Antwort von yt-dlp unlesbar' }; }
  }

  const chUrl = e => e.channel_url || e.uploader_url || (e.channel_id ? `https://www.youtube.com/channel/${e.channel_id}` : '');
  const entry = e => {
    const id = e.id;
    const url = (e.url && /^https?:/.test(e.url)) ? e.url : `https://www.youtube.com/watch?v=${id}`;
    return {
      type: 'video', id, url, title: e.title || '(ohne Titel)', channel: e.channel || e.uploader || '', channelUrl: chUrl(e),
      duration: +e.duration || 0, views: +e.view_count || 0,
      live: e.live_status === 'is_live' || !!e.is_live, short: /\/shorts\//.test(url),
      thumb: isId(id) ? thumbOf(id) : bestThumb(e.thumbnails)
    };
  };
  const listId = e => { const m = /[?&]list=([\w-]+)/.exec(e.url || ''); return m ? m[1] : (/^(PL|OL|UU|FL|RD|LL)[\w-]+$/.test(e.id || '') ? e.id : null); };
  const plEntry = e => {
    const id = listId(e);
    return { type: 'playlist', id, url: `https://www.youtube.com/playlist?list=${id}`, title: e.title || 'Playlist', channel: e.channel || e.uploader || '', channelUrl: chUrl(e), count: +e.playlist_count || 0, thumb: bestThumb(e.thumbnails) };
  };
  const chEntry = e => ({
    type: 'channel', id: e.channel_id || e.id, url: e.url && /^https?:/.test(e.url) ? e.url : `https://www.youtube.com/channel/${e.channel_id || e.id}`,
    title: e.channel || e.title || e.uploader || 'Kanal', followers: +e.channel_follower_count || 0, thumb: bestThumb(e.thumbnails), description: String(e.description || '').slice(0, 200)
  });
  const classify = e => {
    if (!e) return null;
    const u = e.url || '';
    if (isId(e.id) && (!e.ie_key || e.ie_key === 'Youtube')) return entry(e);
    if (listId(e) && !/\/(channel|@|c\/|user)/.test(u)) return plEntry(e);
    if (/\/(channel\/|@|c\/|user\/)/.test(u) || /^UC[\w-]{22}$/.test(e.id || '')) return chEntry(e);
    return null;
  };
  const videoEntries = list => (list || []).filter(e => e && isId(e.id) && (!e.ie_key || e.ie_key === 'Youtube')).map(entry);
  const anyEntries = list => (list || []).map(classify).filter(Boolean);

  /* ---------- Suche & Auflösen ---------- */
  async function search(q, n = 24) {
    const j = await json([...common(), '--flat-playlist', '-J', `ytsearch${Math.min(80, n)}:${q}`], 60000);
    if (j.error) return { ok: false, error: j.error };
    return { ok: true, entries: anyEntries(j.entries) };
  }

  function kindOf(url) {
    let u; try { u = new URL(url); } catch (e) { return null; }
    if (!/(^|\.)youtube\.com$|(^|\.)youtu\.be$|(^|\.)youtube-nocookie\.com$/.test(u.hostname)) return 'other';
    if (u.hostname.endsWith('youtu.be') || u.searchParams.get('v') || /^\/(shorts|live|embed)\//.test(u.pathname)) return 'video';
    if (u.searchParams.get('list')) return 'list';
    if (/^\/(@|channel\/|c\/|user\/)/.test(u.pathname)) return 'channel';
    return 'video';
  }

  const chBase = url => { const u = new URL(url); u.search = ''; u.hash = ''; u.pathname = u.pathname.replace(/\/(videos|shorts|streams|playlists|featured|community|about|podcasts|releases)\/?$/, '').replace(/\/$/, ''); return u.toString(); };

  async function resolve(url) {
    const k = kindOf(url);
    if (!k) return { ok: false, error: 'Das ist kein gültiger Link.' };
    if (k === 'channel') return { ok: true, type: 'channel', url: chBase(url) };
    if (k === 'list') return playlist(url, 200);
    const j = await json([...common(), '--flat-playlist', '-J', '--no-playlist', url], 60000);
    if (j.error) return { ok: false, error: j.error };
    if (j._type === 'playlist') return { ok: true, type: 'list', title: j.title || 'Playlist', channel: j.channel || j.uploader || '', url, entries: videoEntries(j.entries) };
    return { ok: true, type: 'video', entry: entry(j) };
  }

  async function playlist(url, n = 200) {
    const j = await json([...common(), '--flat-playlist', '-J', '--playlist-end', String(n), url], 90000);
    if (j.error) return { ok: false, error: j.error };
    const entries = videoEntries(j.entries);
    return {
      ok: true, type: 'list', url: j.webpage_url || url, id: j.id, title: j.title || 'Playlist',
      channel: j.channel || j.uploader || '', channelUrl: chUrl(j), count: +j.playlist_count || entries.length,
      description: String(j.description || '').slice(0, 1000), thumb: (entries[0] || {}).thumb || bestThumb(j.thumbnails), entries
    };
  }

  // Kanal mit Reitern: videos, shorts, streams, playlists
  async function channel(url, tab = 'videos', n = 30) {
    const base = chBase(url);
    const j = await json([...common(), '--flat-playlist', '-J', '--playlist-end', String(Math.min(300, n)), `${base}/${tab}`], 90000);
    if (j.error) {
      if (/does not have a|tab/i.test(j.error)) return { ok: true, url: base, tab, empty: true, entries: [], title: '', error: j.error };
      return { ok: false, error: j.error };
    }
    const T = j.thumbnails || [];
    const avatar = bestThumb(T, t => /avatar/.test(t.id || '') || (t.width && t.height && Math.abs(t.width - t.height) < 10));
    const banner = bestThumb(T, t => /banner/.test(t.id || '') && !/tv/.test(t.id || '')) || bestThumb(T, t => t.width && t.height && t.width > t.height * 3);
    const name = j.channel || j.uploader || String(j.title || '').replace(/\s+-\s+(Videos|Shorts|Live|Playlists|Home)$/i, '');
    return {
      ok: true, url: base, tab, title: name, handle: (/\/(@[^/?]+)/.exec(base) || [])[1] || '',
      followers: +j.channel_follower_count || 0, description: String(j.description || '').slice(0, 1500), avatar, banner,
      entries: tab === 'playlists' ? (j.entries || []).map(e => listId(e) ? plEntry(e) : null).filter(Boolean) : videoEntries(j.entries),
      more: (j.entries || []).length >= Math.min(300, n)
    };
  }

  /* ---------- Wiedergabe ---------- */
  const watchFmt = q => {
    if (q === 'compat') return '18/b[ext=mp4][vcodec!=none][acodec!=none]/b';
    q = +q || 1080;
    if (q > 1080) return `bv*[height<=${q}]+ba/b[height<=${q}]/b`;
    return `bv*[height<=${q}][vcodec^=avc1]+ba[ext=m4a]/bv*[height<=${q}]+ba/b[height<=${q}]/b`;
  };

  async function info(url, q) {
    await media.ready;
    const j = await json([...common(), '-J', '--no-playlist', '-f', watchFmt(q), url], 90000);
    if (j.error) return { ok: false, error: j.error };
    const rf = (j.requested_formats && j.requested_formats.length ? j.requested_formats : [j]).filter(f => f && f.url);
    if (!rf.length) return { ok: false, error: 'Keine abspielbare Version gefunden.' };
    rf.sort((a, b) => (b.vcodec && b.vcodec !== 'none' ? 1 : 0) - (a.vcodec && a.vcodec !== 'none' ? 1 : 0));
    const live = !!j.is_live;
    const stream = media.registerRemote({
      inputs: rf.map(f => ({
        url: f.url, headers: f.http_headers || j.http_headers || {},
        direct: /^https?$/.test(f.protocol || 'https') && !/\.m3u8|manifest/.test(f.url),
        chunk: (f.downloader_options || {}).http_chunk_size
      })),
      live
    });
    log(`[play] ${j.id} ${rf.map(f => (f.format_id || '?') + ':' + (f.protocol || '?')).join('+')} ${live ? 'LIVE' : ''}`);
    const vf = rf.find(f => f.vcodec && f.vcodec !== 'none') || {}, af = rf.find(f => f.acodec && f.acodec !== 'none') || {};
    const heights = [...new Set((j.formats || []).filter(f => f.vcodec && f.vcodec !== 'none' && f.height >= 144).map(f => f.height))].sort((a, b) => b - a);
    const subs = [];
    for (const [lang, arr] of Object.entries(j.subtitles || {})) {
      if (/live_chat/.test(lang)) continue;
      const v = (arr || []).find(x => x.ext === 'vtt');
      if (v) subs.push({ lang, name: (arr.find(x => x.name) || {}).name || lang, auto: false, url: v.url });
    }
    for (const [lang, arr] of Object.entries(j.automatic_captions || {})) {
      if (!/-orig$/.test(lang) && !/^(de|en)$/.test(lang)) continue;
      const v = (arr || []).find(x => x.ext === 'vtt');
      if (v) subs.push({ lang: lang.replace(/-orig$/, ''), name: ((arr.find(x => x.name) || {}).name || lang) + ' (automatisch)', auto: true, url: v.url });
    }
    return {
      ok: true, id: j.id, url: j.webpage_url || url, title: j.title || '', channel: j.channel || j.uploader || '',
      channelUrl: chUrl(j), duration: live ? 0 : (+j.duration || 0), live,
      views: +j.view_count || 0, likes: +j.like_count || 0, date: j.upload_date || '',
      description: String(j.description || '').slice(0, 6000),
      thumb: isId(j.id) ? `https://i.ytimg.com/vi/${j.id}/hqdefault.jpg` : (j.thumbnail || ''),
      chapters: (j.chapters || []).map(c => ({ start: +c.start_time || 0, end: +c.end_time || 0, title: c.title || '' })),
      stream, height: vf.height || j.height || 0, fps: vf.fps || j.fps || 0,
      vcodec: (vf.vcodec || '').split('.')[0], acodec: (af.acodec || '').split('.')[0], heights, subs
    };
  }

  /* ---------- Downloads ---------- */
  const pub = j => ({
    id: j.id, url: j.url, title: j.title, channel: j.channel, thumb: j.thumb, kind: j.kind, label: j.label,
    playlist: j.playlist, plTitle: j.plTitle, plIndex: j.plIndex, plCount: j.plCount, status: j.status, percent: j.percent, speed: j.speed, eta: j.eta, item: j.item, items: j.items,
    current: j.current, files: j.files, error: j.error, dir: j.dir, created: j.created, finished: j.finished
  });
  let saveT;
  function save() {
    clearTimeout(saveT);
    saveT = setTimeout(() => {
      const list = [...jobs.values()].filter(j => ['done', 'error', 'canceled'].includes(j.status)).slice(-300).map(pub);
      fs.promises.writeFile(histFile, JSON.stringify(list)).catch(() => {});
    }, 500);
  }
  try {
    for (const j of JSON.parse(fs.readFileSync(histFile, 'utf8'))) { j.id = ++jobSeq; jobs.set(j.id, j); }
  } catch (e) {}

  const lastSent = new Map();
  function emit(j, force) {
    const now = Date.now();
    if (!force && now - (lastSent.get(j.id) || 0) < 250) return;
    lastSent.set(j.id, now);
    notify('dl-update', pub(j));
  }

  // Ganze Playlist: jedes Video wird ein eigener Download (eigener Fortschritt, einzeln
  // abbrechen/wiederholen), abgelegt nummeriert im Ordner der Playlist.
  async function addList(o) {
    const r = await playlist(o.url, 1000);
    const entries = (r && r.ok && r.entries) ? r.entries.filter(e => e && e.url) : [];
    if (!entries.length) return [add({ ...o, playlist: true })];   // Rückfall: wie bisher in einem Durchgang
    const plTitle = o.plTitle || r.title || o.title || 'Playlist';
    const width = Math.max(2, String(entries.length).length);
    return entries.map((e, i) => add({
      url: e.url, title: e.title, channel: e.channel || o.channel || r.channel || '', thumb: e.thumb || '',
      kind: o.kind, quality: o.quality, videoFormat: o.videoFormat, audioFormat: o.audioFormat,
      plTitle, plIndex: i + 1, plCount: entries.length, plWidth: width
    }));
  }

  function add(o) {
    if (o.playlist && !o.single) return addList({ ...o, single: true });
    const s = settings.get();
    const kind = o.kind === 'audio' ? 'audio' : 'video';
    const q = o.quality || s.videoQuality, vf = o.videoFormat || s.videoFormat, af = o.audioFormat || s.audioFormat;
    const label = kind === 'audio'
      ? { mp3: 'Audio · MP3', m4a: 'Audio · M4A', best: 'Audio · Original' }[af] || 'Audio'
      : `Video · ${q === 'best' ? 'Beste' : q + 'p'} · ${vf === 'best' ? 'MKV' : 'MP4'}`;
    const j = {
      id: ++jobSeq, url: o.url, title: o.title || o.url, channel: o.channel || '', thumb: o.thumb || '',
      kind, q, vf, af, label, playlist: !!o.playlist, status: 'queued',
      plTitle: o.plTitle || '', plIndex: +o.plIndex || 0, plCount: +o.plCount || 0, plWidth: +o.plWidth || 3, percent: 0, speed: '', eta: '',
      item: 0, items: 0, current: '', files: [], error: '', dir: kind === 'audio' ? s.audioDir : s.videoDir,
      created: Date.now(), phase: 0, lastP: 0
    };
    jobs.set(j.id, j); emit(j, true); pump();
    return pub(j);
  }

  function pump() {
    const max = Math.max(1, Math.min(4, settings.get().parallel || 2));
    const running = [...jobs.values()].filter(j => j.status === 'running' || j.status === 'processing').length;
    const next = [...jobs.values()].filter(j => j.status === 'queued').slice(0, Math.max(0, max - running));
    next.forEach(start);
  }

  function argsFor(j) {
    const s = settings.get();
    const a = [...common(), '--newline', '--progress', '--no-simulate', '--no-mtime', '--windows-filenames',
      '--trim-filenames', '160', '--no-overwrites', '--embed-metadata', '--embed-thumbnail', '--convert-thumbnails', 'jpg',
      '--print', 'before_dl:[LSTART] %(playlist_index|0)s|%(n_entries|0)s|%(title)s',
      '--print', 'after_move:[LFILE] %(filepath)s',
      '--progress-template', 'download:[LPROG] %(progress._percent_str)s|%(progress._speed_str)s|%(progress._eta_str)s',
      j.playlist ? '--yes-playlist' : '--no-playlist'];
    if (j.kind === 'audio') {
      if (j.af === 'mp3') a.push('-f', 'ba/b', '-x', '--audio-format', 'mp3', '--audio-quality', '320K');
      else if (j.af === 'm4a') a.push('-f', 'ba[ext=m4a]/ba/b', '-x', '--audio-format', 'm4a', '--audio-quality', '0');
      else a.push('-f', 'ba/b', '-x');
    } else {
      const h = j.q === 'best' ? '' : `[height<=${j.q}]`;
      if (j.vf === 'best') a.push('-f', `bv*${h}+ba/b${h}/b`, '--merge-output-format', 'mkv');
      else a.push('-f', `bv*${h}[vcodec^=avc1]+ba[ext=m4a]/b${h}[ext=mp4]/bv*${h}+ba/b${h}/b`, '--merge-output-format', 'mp4');
      a.push('--embed-chapters');
      if (s.embedSubs) a.push('--write-subs', '--sub-langs', 'de.*,en.*,-live_chat', '--embed-subs');
    }
    // Playlist-Titel als fester Ordnername: für Windows bereinigen, % für yt-dlp verdoppeln
    const safe = t => String(t).replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').replace(/[. ]+$/, '').trim().slice(0, 120).replace(/%/g, '%%') || 'Playlist';
    const plDir = j.plTitle ? `${safe(j.plTitle)}/${String(j.plIndex).padStart(j.plWidth || 3, '0')} - ` : '';
    const folder = (s.byChannel ? '%(channel,uploader|YouTube)s/' : '') + (j.playlist ? '%(playlist_title|Playlist)s/%(playlist_index)03d - ' : plDir);
    a.push('-P', j.dir, '-o', folder + '%(title)s.%(ext)s', j.url);
    return a;
  }

  function start(j) {
    if (!ytdlp) { j.status = 'error'; j.error = 'yt-dlp fehlt – build.bat erneut ausführen.'; emit(j, true); return; }
    try { fs.mkdirSync(j.dir, { recursive: true }); } catch (e) {}
    j.status = 'running'; j.percent = 0; j.error = ''; j.phase = 0; j.lastP = 0; j.files = []; j.started = Date.now();
    const p = spawn(ytdlp, argsFor(j), { env: ENV, windowsHide: true });
    j.proc = p;
    let buf = '', err = '';
    const parts = j.kind === 'video' ? 2 : 1;
    const onLine = line => {
      if (line.startsWith('[LSTART] ')) {
        const [i, n, ...t] = line.slice(9).split('|');
        j.item = +i || 0; j.items = +n || 0; j.current = t.join('|'); j.phase = 0; j.lastP = 0;
        if (!j.playlist && j.current) j.title = j.current;
        j.status = 'running';
      } else if (line.startsWith('[LPROG] ')) {
        const [pc, sp, eta] = line.slice(8).split('|').map(x => (x || '').trim());
        const v = parseFloat(pc);
        if (isFinite(v)) {
          if (v + 20 < j.lastP) j.phase = Math.min(parts - 1, j.phase + 1);
          j.lastP = v;
          let frac = parts === 2 ? (j.phase === 0 ? v * .85 : 85 + v * .15) / 100 : v / 100;
          if (j.items > 1 && j.item > 0) frac = ((j.item - 1) + frac) / j.items;
          j.percent = Math.max(j.percent * (j.items > 1 ? 1 : 0), Math.min(99.5, frac * 100));
          if (v >= 100 && j.phase === parts - 1 && !(j.items > 1 && j.item < j.items)) j.status = 'processing';
        }
        j.speed = /NA|Unknown/.test(sp) ? '' : sp; j.eta = /NA|Unknown/.test(eta) ? '' : eta;
      } else if (line.startsWith('[LFILE] ')) {
        j.files.push(line.slice(8).trim());
      }
      emit(j);
    };
    p.stdout.on('data', d => {
      buf += d.toString('utf8');
      let i; while ((i = buf.indexOf('\n')) >= 0) { onLine(buf.slice(0, i).replace(/\r$/, '')); buf = buf.slice(i + 1); }
    });
    p.stderr.on('data', d => { err = (err + d.toString('utf8')).slice(-6000); });
    p.on('error', e => { j.status = 'error'; j.error = 'yt-dlp konnte nicht gestartet werden: ' + e.message; });
    p.on('close', code => {
      if (buf) onLine(buf);
      j.proc = null; j.finished = Date.now();
      if (j.status === 'canceled') { /* bleibt abgebrochen */ }
      else if (code === 0 && hooks.afterDone) {
        // z. B. Android: fertige Dateien in die Mediathek (Filme/Musik) verschieben
        j.status = 'processing'; j.percent = 99.5; j.speed = ''; j.eta = ''; emit(j, true);
        Promise.resolve().then(() => hooks.afterDone(pub(j))).then(files => {
          if (Array.isArray(files) && files.length) j.files = files;
          j.status = 'done'; j.percent = 100;
        }).catch(e => { j.status = 'error'; j.error = 'Ablegen fehlgeschlagen: ' + (e && e.message || e); })
          .then(() => { emit(j, true); save(); pump(); });
        return;
      }
      else if (code === 0) { j.status = 'done'; j.percent = 100; j.speed = ''; j.eta = ''; }
      else { j.status = 'error'; j.error = j.error || lastErr(err); }
      emit(j, true); save(); pump();
    });
  }

  function killTree(p) {
    if (!p) return;
    if (process.platform === 'win32') spawn('taskkill', ['/pid', String(p.pid), '/T', '/F'], { windowsHide: true });
    else try { p.kill('SIGKILL'); } catch (e) {}
  }
  function cancel(id) {
    const j = jobs.get(id); if (!j) return;
    if (j.status === 'queued' || j.status === 'running' || j.status === 'processing') {
      j.status = 'canceled'; j.speed = ''; j.eta = ''; killTree(j.proc); emit(j, true); save(); pump();
    }
  }
  function retry(id) {
    const j = jobs.get(id); if (!j || !['error', 'canceled'].includes(j.status)) return;
    j.status = 'queued'; j.error = ''; j.percent = 0; emit(j, true); pump();
  }
  function remove(id) {
    const j = jobs.get(id); if (!j) return;
    if (j.proc) { j.status = 'canceled'; killTree(j.proc); }
    jobs.delete(id); notify('dl-remove', id); save();
  }
  function clearDone() {
    for (const [id, j] of jobs) if (['done', 'error', 'canceled'].includes(j.status)) { jobs.delete(id); notify('dl-remove', id); }
    save();
  }
  const list = () => [...jobs.values()].map(pub);
  function stopAll() { for (const j of jobs.values()) if (j.proc) killTree(j.proc); }

  async function diagnose() {
    const out = [];
    const ex = (bin, args) => new Promise(r => { if (!bin) return r(null); execFile(bin, args, { env: ENV, windowsHide: true, timeout: 20000 }, (e, o, er) => r(e ? null : String(o || er).trim().split(/\r?\n/)[0])); });
    out.push('yt-dlp:  ' + (ytdlp ? (await ex(ytdlp, ['--version'])) || 'startet nicht' : 'FEHLT'));
    out.push('Deno:    ' + (deno ? (await ex(deno, ['--version'])) || 'startet nicht' : 'FEHLT – YouTube eingeschränkt'));
    out.push('FFmpeg:  ' + (ffmpegDir ? ((await ex(path.join(ffmpegDir, 'ffmpeg' + (process.platform === 'win32' ? '.exe' : '')), ['-version'])) || 'startet nicht') : 'FEHLT'));
    const t0 = Date.now(), s = await search('lumen test', 3);
    out.push('Suche:   ' + (s.ok ? `OK (${s.entries.length} Treffer, ${((Date.now() - t0) / 1000).toFixed(1)} s)` : 'FEHLER – ' + s.error));
    if (s.ok) {
      const v = s.entries.find(e => e.type === 'video');
      if (v) {
        const t1 = Date.now(), i = await info(v.url, 720);
        out.push('Video:   ' + (i.ok ? `OK (${i.height}p ${i.vcodec}/${i.acodec}, ${((Date.now() - t1) / 1000).toFixed(1)} s)` : 'FEHLER – ' + i.error));
        if (i.ok && hooks.streamTest) {
          const ok = await hooks.streamTest(i.stream).catch(() => false);
          out.push('Stream:  ' + (ok ? 'OK – Daten kommen an' : 'FEHLER – keine Daten (Details im Protokoll)'));
        } else if (i.ok) {
          const ok = await new Promise(r => { require('http').get(i.stream + '?t=5', res => { let n = 0; res.on('data', d => { n += d.length; if (n > 200000) { res.destroy(); r(true); } }); res.on('end', () => r(n > 200000)); res.on('error', () => r(n > 200000)); }).on('error', () => r(false)); setTimeout(() => r(false), 25000); });
          out.push('Stream:  ' + (ok ? 'OK – Daten kommen an' : 'FEHLER – keine Daten (Details im Protokoll)'));
        }
      }
    }
    log('[diagnose] ' + out.join(' | '));
    return out.join('\n');
  }

  async function version() { const r = await run(['--version'], 20000); return r.code === 0 ? r.out.trim() : null; }
  async function update() {
    const r = await run(['-U'], 180000);
    const txt = (r.out + '\n' + r.err).trim().split(/\r?\n/).filter(Boolean).pop() || '';
    return { ok: r.code === 0, message: txt, version: await version() };
  }

  // Nach der Anmeldung: alle Downloads, die an der Anmeldung gescheitert sind, neu starten
  function retryLogin() {
    let n = 0;
    for (const j of jobs.values()) if (j.status === 'error' && j.error === LOGIN_MSG) { retry(j.id); n++; }
    return n;
  }

  return { search, resolve, playlist, channel, diagnose, info, add, cancel, retry, retryLogin, remove, clearDone, list, stopAll, version, update, kindOf };
};
