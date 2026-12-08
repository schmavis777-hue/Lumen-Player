'use strict';
/*
 * Lumen Disc-Engine
 * - findet optische Laufwerke und merkt, wenn eine Disc eingelegt oder entfernt wird
 * - DVD-Video: liest die IFO-Dateien (Titel, Laufzeit, Ton- und Untertitelsprachen),
 *   findet den Hauptfilm und baut die VOB-Kette für FFmpeg
 * - erkennt Kopierschutz (CSS bei DVD, AACS bei Blu-ray) – Lumen umgeht ihn nicht
 * - Blu-ray ohne Kopierschutz, Daten-Discs mit Mediendateien, Hinweis bei Audio-CDs
 */
const fs = require('fs');
const path = require('path');
const os = require('os');
const { execFile } = require('child_process');

const MEDIA = /\.(mp4|m4v|mov|mkv|webm|avi|divx|wmv|flv|mpg|mpeg|ts|m2ts|vob|3gp|ogv|mp3|m4a|aac|flac|wav|ogg|opus|wma)$/i;
const withTimeout = (p, ms, fb) => Promise.race([p, new Promise(r => setTimeout(() => r(fb), ms))]);
const ls = dir => withTimeout(fs.promises.readdir(dir, { withFileTypes: true }).catch(() => null), 2500, null);
const findName = (list, name) => (list || []).find(e => e.name.toUpperCase() === name.toUpperCase());

/* ---------- IFO-Parser (DVD-Video-Spezifikation, VTSI_MAT) ---------- */
const AUDIO_CODEC = { 0: 'ac3', 2: 'mp2', 3: 'mp2', 4: 'lpcm', 6: 'dts' };
const bcd = b => ((b >> 4) & 0xf) * 10 + (b & 0xf);
const langCode = (b, o) => { const a = b[o], c = b[o + 1]; return a >= 0x61 && a <= 0x7a && c >= 0x61 && c <= 0x7a ? String.fromCharCode(a, c) : ''; };

function parseVtsIfo(buf) {
  if (!buf || buf.length < 0x400 || buf.toString('ascii', 0, 12) !== 'DVDVIDEO-VTS') return null;
  const audio = [], subs = [];
  const nA = Math.min(8, buf.readUInt16BE(0x202));
  for (let i = 0; i < nA; i++) {
    const o = 0x204 + i * 8;
    audio.push({ n: i, codec: AUDIO_CODEC[buf[o] >> 5] || 'audio', ch: (buf[o + 1] & 7) + 1, lang: (buf[o] & 0x0c) ? langCode(buf, o + 2) : '' });
  }
  const nS = Math.min(32, buf.readUInt16BE(0x254));
  for (let i = 0; i < nS; i++) {
    const o = 0x256 + i * 6;
    subs.push({ n: i, lang: langCode(buf, o + 2) });
  }
  const wide = ((buf[0x200] >> 2) & 3) === 3;
  const durations = [];
  try {
    const pg = buf.readUInt32BE(0xcc) * 2048;
    if (pg > 0 && pg + 8 < buf.length) {
      const n = Math.min(99, buf.readUInt16BE(pg));
      for (let j = 0; j < n; j++) {
        const e = pg + 8 + j * 8;
        if (e + 8 > buf.length) break;
        const p = pg + buf.readUInt32BE(e + 4);
        if (p + 8 > buf.length) break;
        durations.push(bcd(buf[p + 4]) * 3600 + bcd(buf[p + 5]) * 60 + bcd(buf[p + 6]));
      }
    }
  } catch (e) {}
  const max = durations.length ? Math.max(...durations) : 0, total = durations.reduce((a, b) => a + b, 0);
  // Ein langer Film-PGC: dessen Länge. Viele ähnlich lange (Serien-Episoden): Summe.
  return { audio, subs, wide, durations, duration: max >= total * 0.6 ? max : total };
}

/* ---------- Kopierschutz erkennen (ohne ihn zu umgehen) ---------- */
// DVD/CSS: PES-Pakete mit gesetzten Scrambling-Bits oder Lesefehler bei verschlüsselten Sektoren
async function cssProtected(file, size) {
  let fd;
  try {
    fd = await fs.promises.open(file, 'r');
    const buf = Buffer.alloc(2048);
    let checked = 0, scrambled = 0;
    for (const f of [0.15, 0.3, 0.45, 0.6, 0.75, 0.9]) {
      const pos = Math.floor(size * f / 2048) * 2048;
      const { bytesRead } = await fd.read(buf, 0, 2048, pos);
      if (bytesRead < 2048 || buf.readUInt32BE(0) !== 0x000001ba) continue;
      const p = 14 + (buf[13] & 7);
      if (buf.readUIntBE(p, 3) !== 0x000001) continue;
      const sid = buf[p + 3];
      if (sid !== 0xe0 && sid !== 0xbd && (sid & 0xe0) !== 0xc0) continue;
      checked++;
      if ((buf[p + 6] >> 4) & 3) scrambled++;
    }
    return checked ? scrambled > 0 : false;
  } catch (e) {
    return true; // Laufwerk verweigert verschlüsselte Sektoren ohne Authentifizierung
  } finally { if (fd) await fd.close().catch(() => {}); }
}

/* ---------- DVD analysieren ---------- */
async function analyzeDvd(root) {
  const dir = path.join(root, 'VIDEO_TS');
  const entries = await ls(dir);
  if (!entries) return null;
  const sets = new Map();
  for (const e of entries) {
    const m = /^VTS_(\d\d)_(\d)\.VOB$/i.exec(e.name);
    if (!m || m[2] === '0') continue;
    const st = await fs.promises.stat(path.join(dir, e.name)).catch(() => null);
    if (!st) continue;
    const k = +m[1];
    if (!sets.has(k)) sets.set(k, { vts: k, files: [], size: 0 });
    const s = sets.get(k);
    s.files.push({ n: +m[2], file: path.join(dir, e.name), size: st.size });
    s.size += st.size;
  }
  const titles = [];
  for (const s of sets.values()) {
    s.files.sort((a, b) => a.n - b.n);
    const ifoE = findName(entries, `VTS_${String(s.vts).padStart(2, '0')}_0.IFO`) || findName(entries, `VTS_${String(s.vts).padStart(2, '0')}_0.BUP`);
    let ifo = null;
    if (ifoE) { try { ifo = parseVtsIfo(await fs.promises.readFile(path.join(dir, ifoE.name))); } catch (e) {} }
    titles.push({
      vts: s.vts, size: s.size, files: s.files.map(f => f.file),
      input: 'concat:' + s.files.map(f => f.file).join('|'),
      duration: ifo ? ifo.duration : 0, parts: ifo ? ifo.durations.filter(d => d > 60).length : 0,
      audio: ifo ? ifo.audio : [], subs: ifo ? ifo.subs : [], wide: ifo ? ifo.wide : false
    });
  }
  // Menüs, Trailer und Logos aussortieren, nach Grösse sortieren
  const real = titles.filter(t => t.size > 20e6 || t.duration > 120).sort((a, b) => b.size - a.size);
  if (!real.length) return { type: 'dvd', titles: [], main: null, protected: false };
  const main = real[0];
  const big = main.files[0];
  const bigSize = (await fs.promises.stat(big).catch(() => ({ size: 0 }))).size;
  return { type: 'dvd', titles: real, main: main.vts, protected: await cssProtected(big, bigSize) };
}

/* ---------- Blu-ray analysieren ---------- */
async function analyzeBluray(root, rootEntries) {
  const dir = path.join(root, 'BDMV', 'STREAM');
  const entries = await ls(dir);
  if (!entries) return null;
  const files = [];
  for (const e of entries) {
    if (!/\.m2ts$/i.test(e.name)) continue;
    const st = await fs.promises.stat(path.join(dir, e.name)).catch(() => null);
    if (st) files.push({ file: path.join(dir, e.name), size: st.size });
  }
  files.sort((a, b) => b.size - a.size);
  let prot = !!findName(rootEntries, 'AACS');
  if (!prot && files[0]) {
    // AACS: in verschlüsselten Einheiten fehlen die TS-Sync-Bytes (0x47) an Position 4 jedes 192-Byte-Pakets
    let fd;
    try {
      fd = await fs.promises.open(files[0].file, 'r');
      const buf = Buffer.alloc(6144), pos = Math.floor(files[0].size / 2 / 6144) * 6144;
      const { bytesRead } = await fd.read(buf, 0, 6144, pos);
      let ok = 0; for (let k = 1; k < 32 && k * 192 + 4 < bytesRead; k++) if (buf[k * 192 + 4] === 0x47) ok++;
      prot = ok < 20;
    } catch (e) { prot = true; } finally { if (fd) await fd.close().catch(() => {}); }
  }
  return {
    type: 'bluray', protected: prot,
    titles: files.slice(0, 12).filter(f => f.size > 50e6).map((f, i) => ({ vts: i + 1, size: f.size, files: [f.file], input: f.file, duration: 0, audio: [], subs: [] })),
    main: files[0] && files[0].size > 50e6 ? 1 : null
  };
}

module.exports = function createDisc({ notify, log = () => {} }) {
  const discs = new Map();      // root -> info
  let roots = [], labels = {}, timer = null, rootTimer = 0, scanning = false, firstScan = true;
  const extra = (process.env.LUMEN_DISC_TEST || '').split(path.delimiter).filter(Boolean);

  function winDrives() {
    return new Promise(res => {
      execFile('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command',
        "Get-CimInstance Win32_LogicalDisk -Filter 'DriveType=5' | ForEach-Object { $_.DeviceID + '|' + $_.VolumeName }"],
      { windowsHide: true, timeout: 15000 }, (e, out) => {
        if (e) return res(null);
        const r = [], l = {};
        for (const line of String(out).split(/\r?\n/)) {
          const [id, name] = line.trim().split('|');
          if (/^[A-Z]:$/i.test(id || '')) { const root = id.toUpperCase() + '\\'; r.push(root); l[root] = (name || '').trim(); }
        }
        res({ r, l });
      });
    });
  }
  async function listRoots() {
    if (process.platform === 'win32') {
      const d = await winDrives();
      if (d) { labels = d.l; return [...d.r, ...extra]; }
      // Notlösung ohne PowerShell: typische Laufwerksbuchstaben prüfen
      return [...'DEFGHIJ'].map(c => c + ':\\').concat(extra);
    }
    const dirs = [];
    const scan = async base => { const e = await ls(base); if (e) for (const x of e) if (x.isDirectory()) dirs.push(path.join(base, x.name)); };
    if (process.platform === 'darwin') await scan('/Volumes');
    else { const u = os.userInfo().username; await scan(`/media/${u}`); await scan(`/run/media/${u}`); await scan('/media'); }
    return [...dirs, ...extra];
  }

  async function inspect(root) {
    const entries = await ls(root);
    if (!entries || !entries.length) return null;
    let info = null;
    if (findName(entries, 'VIDEO_TS')) info = await analyzeDvd(root);
    else if (findName(entries, 'BDMV')) info = await analyzeBluray(root, entries);
    else if (entries.some(e => /\.cda$/i.test(e.name))) info = { type: 'audiocd', titles: [], tracks: entries.filter(e => /\.cda$/i.test(e.name)).length };
    else if (process.platform === 'win32' || extra.includes(root)) {
      // Daten-Disc: nur bei optischen Laufwerken (unter macOS/Linux sind das auch USB-Sticks)
      const media = entries.filter(e => e.isFile() && MEDIA.test(e.name)).length + (await Promise.all(entries.filter(e => e.isDirectory()).slice(0, 20).map(async d => {
        const sub = await ls(path.join(root, d.name)); return sub ? sub.filter(x => x.isFile() && MEDIA.test(x.name)).length : 0;
      }))).reduce((a, b) => a + b, 0);
      if (media) info = { type: 'data', titles: [], files: media };
    }
    if (!info) return null;
    const raw = labels[root] || path.basename(root.replace(/[\\/]+$/, '')) || root;
    info.root = root;
    info.drive = process.platform === 'win32' && /^[A-Z]:\\$/i.test(root) ? root.slice(0, 2) : path.basename(root);
    info.label = prettify(raw);
    info.sig = info.type + ':' + raw + ':' + entries.length + ':' + (info.titles[0] ? info.titles[0].size : 0);
    return info;
  }
  const prettify = s => {
    s = String(s || '').replace(/[_.]+/g, ' ').replace(/\s+/g, ' ').trim();
    if (!s || /^[A-Z]:?$/i.test(s)) return 'Disc';
    if (s === s.toUpperCase()) s = s.toLowerCase().replace(/\b\p{L}/gu, c => c.toUpperCase());
    return s.replace(/\b(Cd|Dvd|Bd|Tv|Hd|Uhd)\b/g, m => m.toUpperCase());
  };

  async function scan() {
    if (scanning) return;
    scanning = true;
    try {
      if (!roots.length || Date.now() - rootTimer > 30000) { roots = await listRoots(); rootTimer = Date.now(); }
      const seen = new Set();
      for (const root of roots) {
        const info = await withTimeout(inspect(root).catch(() => null), 20000, undefined);
        if (info === undefined) { if (discs.has(root)) seen.add(root); continue; } // Laufwerk liest noch
        if (!info) continue;
        seen.add(root);
        const old = discs.get(root);
        if (!old || old.sig !== info.sig) {
          if (!labels[root] && process.platform === 'win32' && /^[A-Z]:\\$/i.test(root)) {
            const d = await winDrives(); if (d) { labels = d.l; info.label = prettify(labels[root] || info.label); }
          }
          info.initial = firstScan;
          discs.set(root, info);
          log(`[disc] ${info.type} "${info.label}" in ${info.drive}${info.protected ? ' (kopiergeschützt)' : ''} · ${info.titles.length} Titel`);
          notify('disc', info);
        }
      }
      for (const root of [...discs.keys()]) if (!seen.has(root)) { discs.delete(root); log('[disc] entfernt: ' + root); notify('disc-removed', root); }
    } finally { scanning = false; firstScan = false; }
  }

  function start() { if (!timer) { scan(); timer = setInterval(scan, 2500); } }
  function stop() { clearInterval(timer); timer = null; }
  const list = () => [...discs.values()];

  function eject(root) {
    return new Promise(res => {
      if (process.platform === 'win32') {
        const d = String(root || '').slice(0, 2);
        if (!/^[A-Z]:$/i.test(d)) return res(false);
        execFile('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command',
          `(New-Object -ComObject Shell.Application).Namespace(17).ParseName('${d}').InvokeVerb('Eject')`],
        { windowsHide: true, timeout: 20000 }, e => res(!e));
      } else if (process.platform === 'darwin') execFile('drutil', ['eject'], e => res(!e));
      else execFile('eject', [root], e => res(!e));
    });
  }

  return { start, stop, scan, list, eject, parseVtsIfo };
};
module.exports.parseVtsIfo = parseVtsIfo;
