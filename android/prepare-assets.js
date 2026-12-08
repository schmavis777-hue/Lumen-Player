#!/usr/bin/env node
/* Übernimmt die Oberfläche (app/index.html) und die YouTube-Logik (yt.js) ins
 * Android-Projekt. Die Android-Brücke wird direkt vor dem Hauptskript eingefügt.
 * Aufruf (aus dem Repo-Hauptordner):  node android/prepare-assets.js */
'use strict';
const fs = require('fs');
const path = require('path');

const repo = path.join(__dirname, '..');
const out = path.join(__dirname, 'app', 'src', 'main', 'assets', 'app');

const html = fs.readFileSync(path.join(repo, 'app', 'index.html'), 'utf8');
const ytjs = fs.readFileSync(path.join(repo, 'yt.js'), 'utf8').replace(/^'use strict';\s*/, '');
const bridge = fs.readFileSync(path.join(__dirname, 'bridge.js'), 'utf8');

if (!bridge.includes('/*__YTJS__*/')) throw new Error('Platzhalter in bridge.js fehlt');
const marker = '<script>\n{\nconst N=window.lumen';
const at = html.indexOf(marker);
if (at < 0) throw new Error('Hauptskript in app/index.html nicht gefunden');

const inject = '<script>\n' + bridge.replace('/*__YTJS__*/', () => ytjs).replace(/<\/script/gi, '<\\/script') + '\n</script>\n';
const result = html.slice(0, at) + inject + html.slice(at);

fs.mkdirSync(out, { recursive: true });
fs.writeFileSync(path.join(out, 'index.html'), result);
console.log('Oberfläche übernommen: ' + path.relative(repo, path.join(out, 'index.html')) + ' (' + Math.round(result.length / 1024) + ' KB)');
