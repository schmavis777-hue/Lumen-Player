'use strict';
/*
 * Lumen Medien-Engine
 * - analysiert Dateien mit ffprobe
 * - spielt Dateien, die Chromium selbst kann, direkt ab (HTTP mit Range)
 * - wandelt alles andere mit ffmpeg in Echtzeit in fragmentiertes MP4 (H.264/AAC) um
 * - liefert Vorschaubilder, Cover-Art und eingebettete Untertitel
 * Der Server lauscht nur auf 127.0.0.1 und liefert nur registrierte Dateien aus.
 */
const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { spawn, execFile } = require('child_process');

const MEDIA_EXT = ['mp4','m4v','mov','mkv','mka','webm','avi','divx','xvid','wmv','wma','asf','flv','f4v','mpg','mpeg','m2v','ts','m2ts','mts','vob','3gp','3g2','ogv','ogm','ogg','oga','opus','mp3','m4a','m4b','aac','flac','wav','aif','aiff','alac','ape','ac3','eac3','dts','wv','tta','amr','au','caf','dsf','rm','rmvb','ra','dv','mxf','weba'];
const SUB_EXT = ['srt','vtt','ass','ssa'];
const MIME = { mp4:'video/mp4', m4v:'video/mp4', mov:'video/mp4', m4a:'audio/mp4', m4b:'audio/mp4', webm:'video/webm', weba:'audio/webm', mkv:'video/webm', mka:'audio/webm', ogg:'audio/ogg', oga:'audio/ogg', ogv:'video/ogg', opus:'audio/ogg', mp3:'audio/mpeg', wav:'audio/wav', flac:'audio/flac', aac:'audio/aac' };

// Was Chromium (in Electron, mit proprietären Codecs) selbst dekodiert
const V_OK = new Set(['h264','vp8','vp9','av1','theora']);
const V_TRY = new Set(['hevc']);           // geht mit Hardware-Decoder, sonst Fallback
const A_OK = new Set(['aac','mp3','opus','vorbis','flac','pcm_s16le','pcm_s24le','pcm_s32le','pcm_f32le','pcm_u8']);
const C_OK = /^(mov,mp4|matroska|ogg$|mp3$|wav$|flac$|aac$)/;
const TEXT_SUB = new Set(['subrip','srt','ass','ssa','webvtt','mov_text','text','subviewer','microdvd']);

module.exports = function createMedia({ ffmpeg, ffprobe, log = () => {}, fetch: netFetch }) {
  const reg = new Map(), byPath = new Map(), procs = new Set();
  let port = 0, lastThumb = null;

  const token = p => {
    if (byPath.has(p)) return byPath.get(p);
    const t = crypto.randomBytes(12).toString('hex');
    reg.set(t, p); byPath.set(p, t); return t;
  };

  const server = http.createServer(handle);
  const ready = new Promise(res => server.listen(0, '127.0.0.1', () => { port = server.address().port; res(port); }));

  function run(bin, args, { timeout = 120000, max = 64e6 } = {}) {
    return new Promise(res => {
      execFile(bin, args, { windowsHide: true, maxBuffer: max, timeout, encoding: 'buffer' }, (err, out) => res(err ? null : out));
    });
  }

  function handle(req, res) {
    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Access-Control-Expose-Headers', 'Content-Length, Content-Range, Accept-Ranges');
    if (req.method === 'OPTIONS') { res.writeHead(204, { 'Access-Control-Allow-Headers': 'Range' }); return res.end(); }
    const u = new URL(req.url, 'http://x');
    const [, kind, t] = u.pathname.split('/');
    if (kind === 'p') { const o = proxies.get(t); if (!o) { res.writeHead(404); return res.end(); } return serveProxy(o, req, res); }
    if (kind === 'y') { const r = remotes.get(t); if (!r) { res.writeHead(404); return res.end(); } return serveRemote(r, u.searchParams, req, res); }
    const p = reg.get(t);
    if (!p) { res.writeHead(404); return res.end(); }
    if (kind === 'f') return serveFile(p, req, res);
    if (kind === 's') return serveStream(p, u.searchParams, req, res);
    if (kind === 'thumb') return serveImage(p, u.searchParams, req, res, false);
    if (kind === 'cover') return serveImage(p, u.searchParams, req, res, true);
    res.writeHead(404); res.end();
  }

  function serveFile(p, req, res) {
    fs.stat(p, (e, st) => {
      if (e) { res.writeHead(404); return res.end(); }
      const size = st.size, type = MIME[path.extname(p).slice(1).toLowerCase()] || 'application/octet-stream';
      const m = /bytes=(\d*)-(\d*)/.exec(req.headers.range || '');
      let s = 0, end = size - 1, code = 200;
      if (m) {
        if (m[1] === '') { s = Math.max(0, size - (+m[2] || 0)); }
        else { s = +m[1]; if (m[2] !== '') end = Math.min(+m[2], size - 1); }
        if (s >= size) { res.writeHead(416, { 'Content-Range': `bytes */${size}` }); return res.end(); }
        code = 206;
      }
      const h = { 'Content-Type': type, 'Content-Length': end - s + 1, 'Accept-Ranges': 'bytes' };
      if (code === 206) h['Content-Range'] = `bytes ${s}-${end}/${size}`;
      res.writeHead(code, h);
      if (req.method === 'HEAD') return res.end();
      const rs = fs.createReadStream(p, { start: s, end });
      rs.on('error', () => res.destroy());
      res.on('close', () => rs.destroy());
      rs.pipe(res);
    });
  }

  function track(ff, req, res) {
    procs.add(ff);
    const kill = () => { try { ff.kill('SIGKILL'); } catch (e) {} };
    req.on('close', kill); res.on('close', kill);
    ff.on('close', () => { procs.delete(ff); res.end(); });
    ff.on('error', () => { procs.delete(ff); res.destroy(); });
    return kill;
  }

  function serveStream(p, q, req, res) {
    const t = Math.max(0, +q.get('t') || 0);
    const a = q.get('a') || '0', vm = q.get('v') || 'x264', vi = +(q.get('vi') || 0), h = +(q.get('h') || 0);
    const burn = q.get('burn');
    const args = ['-hide_banner', '-loglevel', 'error', '-nostdin', ...deep(p)];
    if (t > 0) args.push('-ss', t.toFixed(3));
    args.push('-i', p);
    // Zeilensprung glätten (DVD, TV-Aufnahmen) und anamorphe Pixel quadratisch machen (DVD 16:9)
    const di = q.get('di') === '1' && vm === 'x264', sq = q.get('sq') === '1' && vm === 'x264';
    const pre = di ? 'yadif=0:-1:1' : '', post = sq ? 'scale=trunc(iw*sar/2)*2:ih,setsar=1' : '';
    if (vm !== 'none') {
      if (burn != null && burn !== '') {
        const a = pre ? `[0:v:${vi}]${pre}[d];[d]` : `[0:v:${vi}]`;
        args.push('-filter_complex', `${a}[0:s:${+burn}]overlay=eof_action=pass${post ? ',' + post : ''},format=yuv420p[v]`, '-map', '[v]');
      } else {
        args.push('-map', `0:v:${vi}`);
        const vf = [pre, post].filter(Boolean).join(',');
        if (vf) args.push('-vf', vf);
      }
    }
    if (a !== 'none') args.push('-map', `0:a:${+a}?`);
    if (vm === 'copy') args.push('-c:v', 'copy');
    else if (vm !== 'none') {
      args.push('-c:v', 'libx264', '-preset', h > 1200 ? 'ultrafast' : 'veryfast', '-crf', h > 1200 ? '22' : '20', '-g', '48', '-threads', '0');
      if (burn == null || burn === '') args.push('-pix_fmt', 'yuv420p');
    }
    if (a !== 'none') args.push('-c:a', 'aac', '-b:a', '192k', '-ac', '2');
    args.push('-sn', '-dn', '-map_metadata', '-1', '-max_muxing_queue_size', '4096',
      '-f', 'mp4', '-movflags', 'frag_keyframe+empty_moov+default_base_moof', 'pipe:1');
    const ff = spawn(ffmpeg, args, { windowsHide: true });
    res.writeHead(200, { 'Content-Type': vm === 'none' ? 'audio/mp4' : 'video/mp4', 'Cache-Control': 'no-store' });
    let err = '';
    ff.stderr.on('data', d => { err = (err + d).slice(-3000); });
    ff.on('close', c => { if (c && err && !res.destroyed) log('[ffmpeg] ' + err.trim()); });
    track(ff, req, res);
    ff.stdout.pipe(res);
  }

  // Online-Stream (z. B. YouTube): getrennte Bild- und Tonspur lesen und ohne
  // Neukodierung zu fragmentiertem MP4 zusammensetzen.
  // Direkte HTTP-Quellen laufen über einen eigenen Zwischenserver, der wie yt-dlp
  // nur Stücke von höchstens 10 MB anfragt – YouTube blockt grosse Anfragen.
  const remotes = new Map(), proxies = new Map();
  const rnd = () => crypto.randomBytes(12).toString('hex');
  const cap = m => { if (m.size > 300) m.delete(m.keys().next().value); };
  const sleep = ms => new Promise(r => setTimeout(r, ms));

  function registerProxy(url, headers, chunk) {
    const t = rnd();
    const cl = /[?&]clen=(\d+)/.exec(url);
    proxies.set(t, { url, headers: headers || {}, chunk: Math.min(Math.max(+chunk || 0, 1 << 20), 10485760) || 10485760, size: cl ? +cl[1] : null });
    cap(proxies);
    return `http://127.0.0.1:${port}/p/${t}`;
  }

  async function serveProxy(o, req, res) {
    const m = /bytes=(\d*)-(\d*)/.exec(req.headers.range || '');
    const start = m && m[1] !== '' ? +m[1] : 0;
    const endReq = m && m[2] !== '' ? +m[2] : null;
    const ac = new AbortController();
    let closed = false;
    res.on('close', () => { closed = true; ac.abort(); });
    const fetchChunk = async (a, b) => {
      let last = '';
      for (let i = 0; i < 4; i++) {
        try {
          const r = await (netFetch || fetch)(o.url, { headers: { ...o.headers, Range: `bytes=${a}-${b}` }, signal: ac.signal, redirect: 'follow' });
          if (r.status === 206 || r.status === 200) return r;
          last = 'HTTP ' + r.status;
          try { await r.body.cancel(); } catch (e) {}
          if (r.status === 403 || r.status === 404 || r.status === 410) break;
        } catch (e) { if (closed) throw e; last = e.message; }
        await sleep(300 * (i + 1));
      }
      throw new Error(last || 'Upstream-Fehler');
    };
    try {
      let first = null;
      if (o.size == null) {
        first = await fetchChunk(start, start + o.chunk - 1);
        const cr = /\/(\d+)\s*$/.exec(first.headers.get('content-range') || '');
        if (cr) o.size = +cr[1];
      }
      const size = o.size;
      if (size != null && start >= size) { res.writeHead(416, { 'Content-Range': `bytes */${size}` }); return res.end(); }
      const end = endReq != null ? (size != null ? Math.min(endReq, size - 1) : endReq) : (size != null ? size - 1 : null);
      const h = { 'Content-Type': 'application/octet-stream', 'Accept-Ranges': 'bytes', 'Cache-Control': 'no-store' };
      if (size != null) { h['Content-Range'] = `bytes ${start}-${end}/${size}`; h['Content-Length'] = end - start + 1; res.writeHead(206, h); }
      else res.writeHead(200, h);
      let pos = start;
      while (!closed && (end == null || pos <= end)) {
        const b = end == null ? pos + o.chunk - 1 : Math.min(end, pos + o.chunk - 1);
        const r = first || await fetchChunk(pos, b);
        first = null;
        let got = 0;
        for await (const c of r.body) {
          if (closed) break;
          let buf = Buffer.from(c);
          if (end != null && pos + got + buf.length > end + 1) buf = buf.subarray(0, end + 1 - pos - got);
          if (!buf.length) break;
          got += buf.length;
          if (!res.write(buf)) await new Promise(rs => res.once('drain', rs));
          if (end != null && pos + got > end) break;
        }
        try { await r.body.cancel(); } catch (e) {}
        if (!got) break;
        pos += got;
        if (end == null && got < b - (pos - got) + 1) break;
      }
      res.end();
    } catch (e) {
      if (!closed) {
        log('[proxy] ' + e.message + ' · ' + o.url.slice(0, 90));
        if (!res.headersSent) res.writeHead(502);
        res.end();
      }
    }
  }

  function registerRemote(o) {
    const t = rnd();
    remotes.set(t, {
      live: !!o.live,
      inputs: o.inputs.map(i => i.direct
        ? { url: registerProxy(i.url, i.headers, i.chunk), headers: '' }
        : { url: i.url, headers: i.headers ? Object.entries(i.headers).map(([k, v]) => `${k}: ${v}`).join('\r\n') + '\r\n' : '' })
    });
    cap(remotes);
    return `http://127.0.0.1:${port}/y/${t}`;
  }

  function serveRemote(o, q, req, res) {
    const t = o.live ? 0 : Math.max(0, +q.get('t') || 0);
    const args = ['-hide_banner', '-loglevel', 'error', '-nostdin'];
    for (const inp of o.inputs) {
      args.push('-reconnect', '1', '-reconnect_streamed', '1', '-reconnect_delay_max', '5');
      if (inp.headers) args.push('-headers', inp.headers);
      if (t > 0) args.push('-ss', t.toFixed(3));
      args.push('-i', inp.url);
    }
    if (o.inputs.length > 1) args.push('-map', '0:v:0', '-map', '1:a:0');
    else args.push('-map', '0:v:0?', '-map', '0:a:0?');
    args.push('-c', 'copy', '-strict', '-2');
    if (o.live) args.push('-bsf:a', 'aac_adtstoasc');
    args.push('-f', 'mp4', '-movflags', 'frag_keyframe+empty_moov+default_base_moof', 'pipe:1');
    const ff = spawn(ffmpeg, args, { windowsHide: true });
    res.writeHead(200, { 'Content-Type': 'video/mp4', 'Cache-Control': 'no-store' });
    let err = '';
    ff.stderr.on('data', d => { err = (err + d).slice(-3000); });
    ff.on('close', c => { if (c && err && !res.destroyed) log('[ffmpeg online] ' + err.trim()); });
    track(ff, req, res);
    ff.stdout.pipe(res);
  }

  function serveImage(p, q, req, res, cover) {
    const vi = +(q.get('vi') || 0), t = Math.max(0, +q.get('t') || 0);
    const args = ['-hide_banner', '-loglevel', 'error', '-nostdin', ...deep(p)];
    if (!cover && t > 0) args.push('-ss', String(t));
    args.push('-i', p, '-map', `0:v:${vi}`, '-frames:v', '1',
      '-vf', cover ? "scale='min(640,iw)':-2" : (q.get('sq') === '1' ? 'scale=trunc(iw*sar/2)*2:ih,' : '') + 'scale=320:-2', '-c:v', 'mjpeg', '-q:v', '4', '-f', 'image2pipe', 'pipe:1');
    if (!cover && lastThumb) { try { lastThumb.kill('SIGKILL'); } catch (e) {} }
    const ff = spawn(ffmpeg, args, { windowsHide: true });
    if (!cover) lastThumb = ff;
    res.writeHead(200, { 'Content-Type': 'image/jpeg', 'Cache-Control': cover ? 'max-age=3600' : 'no-store' });
    track(ff, req, res);
    ff.stdout.pipe(res);
  }

  // DVD-VOB-Ketten und Transportströme: Tonspuren/Untertitel erscheinen erst später im Strom
  const deep = p => /^concat:|\.(vob|m2ts|mts|ts|mpg|mpeg)$/i.test(p) ? ['-analyzeduration', '100M', '-probesize', '100M'] : [];
  async function probe(p) {
    const out = await run(ffprobe, ['-v', 'error', ...deep(p), '-print_format', 'json', '-show_format', '-show_streams', p], { timeout: 60000 });
    if (!out) return null;
    try { return JSON.parse(out.toString('utf8')); } catch (e) { return null; }
  }

  const frac = s => { const [a, b] = String(s || '0/1').split('/').map(Number); return b ? a / b : 0; };
  const low = o => Object.fromEntries(Object.entries(o || {}).map(([k, v]) => [k.toLowerCase(), v]));

  async function prepare(p) {
    await ready;
    const j = await probe(p);
    if (!j || !j.format) return { ok: false, error: 'Die Datei ist beschädigt oder kein Medienformat.' };
    const t = token(p), base = `http://127.0.0.1:${port}`;
    const S = j.streams || [];
    const vAll = S.filter(s => s.codec_type === 'video');
    const isPic = s => s.disposition && s.disposition.attached_pic;
    const v = vAll.find(s => !isPic(s)), cov = vAll.find(isPic);
    const auds = S.filter(s => s.codec_type === 'audio'), subs = S.filter(s => s.codec_type === 'subtitle');
    const a = auds[0];
    const fmtName = j.format.format_name || '';
    let vOK = !v || V_OK.has(v.codec_name) || V_TRY.has(v.codec_name);
    if (v && v.codec_name === 'h264' && /10|12|422|444/.test(v.pix_fmt || '')) vOK = false;
    const aOK = !a || A_OK.has(a.codec_name);
    const tags = low(j.format.tags), tg = s => low(s.tags);
    return {
      ok: true,
      direct: C_OK.test(fmtName) && vOK && aOK && (v || a) != null,
      url: `${base}/f/${t}`, stream: `${base}/s/${t}`, thumb: `${base}/thumb/${t}`,
      cover: cov ? `${base}/cover/${t}?vi=${vAll.indexOf(cov)}` : null,
      vi: v ? vAll.indexOf(v) : 0,
      duration: +j.format.duration || (v && +v.duration) || (a && +a.duration) || 0,
      hasVideo: !!v, width: v ? v.width : 0, height: v ? v.height : 0, fps: v ? Math.round(frac(v.avg_frame_rate) * 100) / 100 : 0,
      vcodec: v ? v.codec_name : null, pix: v ? v.pix_fmt : null, acodec: a ? a.codec_name : null, channels: a ? a.channels : 0,
      container: fmtName, bitrate: +j.format.bit_rate || 0, size: +j.format.size || 0,
      canCopy: !!(v && v.codec_name === 'h264' && /^yuvj?420p$/.test(v.pix_fmt || '')),
      interlaced: !!(v && /^(tt|bb|tb|bt)$/.test(v.field_order || '')),
      anamorphic: !!(v && v.sample_aspect_ratio && !/^(1:1|0:1|N\/A)$/.test(v.sample_aspect_ratio)),
      audio: auds.map((s, i) => ({ i, id: s.id || '', codec: s.codec_name, ch: s.channels || 0, lang: tg(s).language || '', title: tg(s).title || '', def: !!(s.disposition && s.disposition.default) })),
      subs: subs.map((s, i) => ({ i, id: s.id || '', codec: s.codec_name, lang: tg(s).language || '', title: tg(s).title || '', text: TEXT_SUB.has(s.codec_name), forced: !!(s.disposition && s.disposition.forced) })),
      title: tags.title || '', artist: tags.artist || tags.album_artist || '', album: tags.album || ''
    };
  }

  async function extractSub(p, i) {
    const out = await run(ffmpeg, ['-hide_banner', '-loglevel', 'error', '-nostdin', '-i', p, '-map', `0:s:${+i}`, '-f', 'webvtt', 'pipe:1'], { timeout: 180000 });
    return out ? out.toString('utf8') : null;
  }

  function decode(buf) {
    if (buf[0] === 0xff && buf[1] === 0xfe) return new TextDecoder('utf-16le').decode(buf);
    if (buf[0] === 0xfe && buf[1] === 0xff) return new TextDecoder('utf-16be').decode(buf);
    try { return new TextDecoder('utf-8', { fatal: true }).decode(buf); } catch (e) { return new TextDecoder('windows-1252').decode(buf); }
  }

  async function readSub(p) {
    const ext = path.extname(p).slice(1).toLowerCase();
    if (!SUB_EXT.includes(ext)) return null;
    if (ext === 'ass' || ext === 'ssa') {
      const out = await run(ffmpeg, ['-hide_banner', '-loglevel', 'error', '-nostdin', '-i', p, '-f', 'webvtt', 'pipe:1'], { timeout: 30000 });
      return out ? { name: path.basename(p), text: out.toString('utf8') } : null;
    }
    try { return { name: path.basename(p), text: decode(await fs.promises.readFile(p)) }; } catch (e) { return null; }
  }

  async function expand(paths) {
    const out = [], seen = new Set();
    const ok = n => { const e = path.extname(n).slice(1).toLowerCase(); return MEDIA_EXT.includes(e) || SUB_EXT.includes(e); };
    async function walk(p, depth) {
      let st; try { st = await fs.promises.stat(p); } catch (e) { return; }
      if (st.isDirectory()) {
        if (depth > 6) return;
        let names = []; try { names = await fs.promises.readdir(p); } catch (e) { return; }
        for (const n of names) if (!n.startsWith('.')) await walk(path.join(p, n), depth + 1);
      } else if (st.isFile() && ok(p) && !seen.has(p)) {
        seen.add(p);
        out.push({ path: p, fname: path.basename(p), rel: path.relative(path.dirname(paths[0] || p), p), size: st.size });
      }
    }
    for (const p of paths) await walk(p, 0);
    return out;
  }

  function close() { for (const f of procs) { try { f.kill('SIGKILL'); } catch (e) {} } server.close(); }

  return { ready, prepare, extractSub, readSub, expand, close, registerRemote, MEDIA_EXT, SUB_EXT };
};
