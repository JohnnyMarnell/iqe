#!/usr/bin/env node
// Differential conformance test: the Java Pixelblaze VM (org.iqe.pb) against
// staff-infection's JS VM, for every pattern in the bundled library.
//
// For each pattern several small renders are made twice — by Node
// (PatternEngine.loadBytecode, the reference) and by the Java CLI (PbRender
// --jobs, one JVM for the whole list) — and compared channel by channel.
//
// Usage:  node scripts/pb-conformance.mjs [--staff DIR] [--only SUBSTR] [--tolerance N]
//                                         [--no-doc] [--min-pass PCT] [--verbose]
//   --staff DIR      staff-infection checkout (default $STAFF_INFECTION, else ../staff-infection)
//   --only SUBSTR    only patterns whose .bin name contains SUBSTR (implies --no-doc)
//   --tolerance N    per-channel tolerance for "close" (default 2, of 255)
//   --no-doc         do not rewrite docs/pb-vm-conformance.md
//   --min-pass PCT   exit 1 if fewer than PCT % of patterns match (default 98)
//   --frames N       frames per render (default 6; any other value implies --no-doc)
//   --golden         also rewrite src/test/resources/pixelblaze/golden.json (the JUnit fixtures):
//                    the reference's frames for a handful of patterns
//   --verbose        print every non-exact job
//
// Nothing is skipped quietly: a pattern the reference cannot run, or that the
// two sides disagree on, is listed by name in the report.

import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { execFileSync, spawnSync } from 'node:child_process';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const require = createRequire(import.meta.url);

const opts = { staff: process.env.STAFF_INFECTION || path.join(repo, '..', 'staff-infection'),
  only: null, tolerance: 2, doc: true, minPass: 98, verbose: false, frames: 6, golden: false };
{
  const a = process.argv.slice(2);
  for (let i = 0; i < a.length; i++) {
    if (a[i] === '--staff') opts.staff = a[++i];
    else if (a[i] === '--only') { opts.only = a[++i]; opts.doc = false; }
    else if (a[i] === '--tolerance') opts.tolerance = +a[++i];
    else if (a[i] === '--no-doc') opts.doc = false;
    else if (a[i] === '--min-pass') opts.minPass = +a[++i];
    else if (a[i] === '--verbose') opts.verbose = true;
    else if (a[i] === '--golden') opts.golden = true;
    else if (a[i] === '--frames') { opts.frames = +a[++i]; opts.doc = opts.doc && opts.frames === 6; }
    else if (a[i] === '-h' || a[i] === '--help') {
      console.log(fs.readFileSync(fileURLToPath(import.meta.url), 'utf8').split('\n')
        .filter((l) => l.startsWith('//')).map((l) => l.slice(3)).join('\n'));
      process.exit(0);
    } else { console.error('unknown argument: ' + a[i]); process.exit(2); }
  }
}
const staff = path.resolve(opts.staff);
const jsDir = path.join(staff, 'src/emulator/js');
if (!fs.existsSync(path.join(jsDir, 'pattern-engine.js'))) {
  console.error(`not a staff-infection checkout: ${staff}\n  (set STAFF_INFECTION or pass --staff DIR)`);
  process.exit(2);
}

// ── the bundle ───────────────────────────────────────────────────────────────────
function readZip(file) {
  const buf = fs.readFileSync(file);
  let eocd = buf.length - 22;
  while (eocd >= 0 && buf.readUInt32LE(eocd) !== 0x06054b50) eocd--;
  if (eocd < 0) throw new Error('not a zip: ' + file);
  const count = buf.readUInt16LE(eocd + 10);
  let o = buf.readUInt32LE(eocd + 16);
  const out = new Map();
  for (let i = 0; i < count; i++) {
    const method = buf.readUInt16LE(o + 10), csize = buf.readUInt32LE(o + 20);
    const nlen = buf.readUInt16LE(o + 28), xlen = buf.readUInt16LE(o + 30), clen = buf.readUInt16LE(o + 32);
    const local = buf.readUInt32LE(o + 42);
    const name = buf.toString('utf8', o + 46, o + 46 + nlen);
    const dataStart = local + 30 + buf.readUInt16LE(local + 26) + buf.readUInt16LE(local + 28);
    const body = buf.subarray(dataStart, dataStart + csize);
    out.set(name, method === 8 ? zlib.inflateRawSync(body) : Buffer.from(body));
    o += 46 + nlen + xlen + clen;
  }
  return out;
}

const bundlePath = path.join(repo, 'src/main/resources/pixelblaze/vm/library.zip');
const bundle = readZip(bundlePath);
const catalog = JSON.parse(bundle.get('catalog.json').toString('utf8'));
let patterns = catalog.patterns;
if (opts.only) patterns = patterns.filter((p) => p.bin.toLowerCase().includes(opts.only.toLowerCase()));
if (!patterns.length) { console.error('no patterns selected'); process.exit(2); }

const work = fs.mkdtempSync(path.join(os.tmpdir(), 'pb-conformance-'));
const binDir = path.join(work, 'bin');
fs.mkdirSync(binDir);
for (const p of patterns) fs.writeFileSync(path.join(binDir, p.bin), bundle.get('bin/' + p.bin));

// ── the reference ────────────────────────────────────────────────────────────────
globalThis.requestAnimationFrame = () => 0;
globalThis.cancelAnimationFrame = () => {};
const { PatternEngine } = require(path.join(jsDir, 'pattern-engine.js'));
const fixtures = require(path.join(jsDir, 'fixtures.js'));
const disasm = require(path.join(jsDir, 'pb-disasm.js'));

// Math.random → mulberry32, as staff-infection's tests/emulator/test-pb-vm.js does;
// PbRandom.mulberry32 in Java draws the same sequence.
function seedRandom(seed) {
  let a = seed >>> 0;
  Math.random = function () {
    a = (a + 0x6D2B79F5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

// The clock*() built-ins read `new Date()`; pin it so both sides see the same instant.
const CLOCK_MS = Date.UTC(2026, 7, 30, 21, 34, 56);   // a Sunday evening in late August
{
  const RealDate = Date;
  globalThis.Date = class extends RealDate {
    constructor(...a) { if (a.length === 0) super(CLOCK_MS); else super(...a); }
    static now() { return CLOCK_MS; }
  };
}

function makeMap(spec, pixels) {
  if (spec === 'none') return null;
  if (spec === 'strip') return fixtures.fixtures.strip(pixels);
  if (spec.startsWith('grid:')) {
    const [cols, rows] = spec.slice(5).split('x').map(Number);
    return fixtures.fixtures.grid(pixels, { rows, cols });
  }
  if (spec.startsWith('cube:')) {
    const n = +spec.slice(5), map = [];
    for (let i = 0; i < Math.min(pixels, n * n * n); i++) {
      const x = i % n, y = Math.floor(i / n) % n, z = Math.floor(i / (n * n));
      map.push([(x + 0.5) / n, (y + 0.5) / n, (z + 0.5) / n]);
    }
    return map;
  }
  throw new Error('bad map ' + spec);
}

const FREQ = Array.from({ length: 32 }, (_, i) => +(0.05 + 0.9 * Math.abs(Math.sin(i * 0.9 + 0.4)) * Math.exp(-i / 40)).toFixed(4));
const AUDIO_VARS = { energyAverage: 0.3125, maxFrequency: 440, maxFrequencyMagnitude: 0.75 };

const hex = (u8) => Buffer.from(u8).toString('hex');

function runReference(job) {
  seedRandom(job.seed);
  const errors = [];
  const e = new PatternEngine({ pixelCount: job.pixels, onError: (er) => errors.push(String(er && er.message || er)) });
  const map = makeMap(job.map, job.pixels);
  if (map) e.setPixelMap(map);
  const res = e.loadBytecode(new Uint8Array(job.bytes));
  if (!res.success) return { loadError: res.error, frames: [], errors };
  e.running = true;
  for (const [k, v] of Object.entries(job.controls)) e.setControl(k, v);
  const frames = [];
  for (let f = 0; f < job.frames; f++) {
    if (job.freq) e.setVar('frequencyData', job.freq);
    for (const [k, v] of Object.entries(job.vars)) e.setVar(k, v);
    e._renderFrame(job.start + f * job.step);
    frames.push(hex(e.getPreviewData()));
  }
  return { frames, errors };
}

// ── jobs ─────────────────────────────────────────────────────────────────────────
const SLIDER_RE = /^slider/, TOGGLE_RE = /^toggle/, INPUT_RE = /^inputNumber/;
const jobs = [];
for (const p of patterns) {
  const bytes = bundle.get('bin/' + p.bin);
  let exportsList = [];
  try { exportsList = disasm.parseContainer(new Uint8Array(bytes)).exports.map((x) => x.name); } catch (e) { /* reported by the run */ }
  const has = (n) => exportsList.includes(n);
  const base = { bin: p.bin, bytes, seed: 20260905, start: 1000, step: 33, frames: opts.frames, freq: null, vars: {}, controls: {} };
  const add = (cfg, extra) => jobs.push({ ...base, ...extra, cfg, id: p.bin + '\u0001' + cfg });
  add('strip24', { pixels: 24, map: 'strip' });
  add('nomap24', { pixels: 24, map: 'none' });
  add('late', { pixels: 24, map: 'strip', start: 5000, step: 1700 });
  if (has('render2D') || has('render3D')) add('grid8x6', { pixels: 48, map: 'grid:8x6' });
  if (has('render3D')) add('cube3', { pixels: 27, map: 'cube:3' });
  if (['frequencyData', 'energyAverage', 'maxFrequency', 'maxFrequencyMagnitude'].some(has)) {
    add('audio', { pixels: 24, map: 'strip', freq: FREQ, vars: AUDIO_VARS });
  }
  const controls = {};
  for (const n of exportsList) {
    if (SLIDER_RE.test(n)) controls[n] = 0.3;
    else if (TOGGLE_RE.test(n)) controls[n] = 1;
    else if (INPUT_RE.test(n)) controls[n] = 2;
  }
  if (Object.keys(controls).length) add('controls', { pixels: 24, map: 'strip', controls });
}

// ── run Node ─────────────────────────────────────────────────────────────────────
console.log(`${patterns.length} patterns, ${jobs.length} renders; reference: ${staff}`);
const tRef = performance.now();
const ref = new Map();
for (const j of jobs) {
  const t0 = performance.now();
  let r;
  try { r = runReference(j); } catch (e) { r = { crash: String(e && e.message || e), frames: [], errors: [] }; }
  r.ms = performance.now() - t0;
  ref.set(j.id, r);
}
console.log(`  node reference: ${((performance.now() - tRef) / 1000).toFixed(1)} s`);

// ── run Java (one JVM) ───────────────────────────────────────────────────────────
const classes = path.join(repo, 'target', 'pb-conformance-classes');
fs.mkdirSync(path.join(classes, 'pixelblaze/vm'), { recursive: true });
const srcDir = path.join(repo, 'src/main/java/org/iqe/pb');
const sources = fs.readdirSync(srcDir).filter((f) => f.endsWith('.java')).map((f) => path.join(srcDir, f));
const cp = path.join(repo, 'vendor/glxstudio.jar');
execFileSync('javac', ['-nowarn', '-cp', cp, '-d', classes, ...sources], { stdio: 'inherit' });
fs.copyFileSync(bundlePath, path.join(classes, 'pixelblaze/vm/library.zip'));

const jobFile = path.join(work, 'jobs.tsv');
fs.writeFileSync(jobFile, jobs.map((j) => {
  const f = ['--id', j.id, '--bin', path.join(binDir, j.bin), '--pixels', j.pixels, '--map', j.map,
    '--frames', j.frames, '--seed', j.seed, '--start', j.start, '--step', j.step, '--clock', CLOCK_MS];
  if (j.freq) f.push('--freq', j.freq.join(','));
  for (const [k, v] of Object.entries(j.vars)) f.push('--var', `${k}=${v}`);
  for (const [k, v] of Object.entries(j.controls)) f.push('--control', `${k}=${v}`);
  return f.join('\t');
}).join('\n') + '\n');

const tJava = performance.now();
const jr = spawnSync('java', ['-cp', classes + path.delimiter + cp, 'org.iqe.pb.PbRender', '--jobs', jobFile],
  { encoding: 'utf8', maxBuffer: 1 << 30 });
if (jr.status !== 0) {
  console.error('java PbRender failed:\n' + jr.stderr);
  process.exit(1);
}
console.log(`  java (one JVM): ${((performance.now() - tJava) / 1000).toFixed(1)} s`);
const java = new Map();
{
  let cur = null;
  for (const line of jr.stdout.split('\n')) {
    if (line.startsWith('# ')) { cur = { frames: [], error: null }; java.set(line.slice(2), cur); }
    else if (line.startsWith('! ')) cur.error = line.slice(2);
    else if (line && cur) cur.frames.push(line);
  }
}

// ── compare ──────────────────────────────────────────────────────────────────────
function diffFrames(a, b) {
  let max = 0, pixels = 0, total = 0;
  for (let f = 0; f < a.length; f++) {
    const x = a[f], y = b[f] || '';
    const n = x.length / 6;
    total += n;
    if (x === y) continue;
    for (let i = 0; i < n; i++) {
      let d = 0;
      for (let c = 0; c < 3; c++) {
        const o = i * 6 + c * 2;
        const dv = Math.abs(parseInt(x.substr(o, 2), 16) - parseInt(y.substr(o, 2) || '0', 16));
        if (dv > d) d = dv;
      }
      if (d) pixels++;
      if (d > max) max = d;
    }
  }
  return { max, pixels, total };
}

// exact | close | mismatch | ref-fails (reference could not run it; Java result is unverifiable)
const RANK = { exact: 0, close: 1, 'ref-fails': 2, mismatch: 3 };
const results = [];
for (const j of jobs) {
  const r = ref.get(j.id), v = java.get(j.id);
  let status, detail = '';
  if (!v) { status = 'mismatch'; detail = 'no Java output'; }
  else if (r.crash || r.loadError) {
    status = 'ref-fails';
    detail = 'JS: ' + (r.loadError || r.crash) + (v.error ? ' · Java: ' + v.error : ' · Java renders it');
  } else if (v.frames.length !== r.frames.length) {
    status = 'mismatch'; detail = `Java produced ${v.frames.length} frames of ${r.frames.length}` + (v.error ? ' — ' + v.error : '');
  } else {
    const d = diffFrames(r.frames, v.frames);
    if (d.max === 0) status = 'exact';
    else if (d.max <= opts.tolerance) { status = 'close'; detail = `${d.pixels}/${d.total} px differ by ≤ ${d.max}`; }
    else { status = 'mismatch'; detail = `${d.pixels}/${d.total} px differ, max Δ ${d.max}`; }
    const jsErr = r.errors.length ? r.errors[0] : null;
    if (status === 'mismatch' || (!!jsErr !== !!v.error)) {
      if (jsErr) detail += ` · JS error: ${jsErr}`;
      if (v.error) detail += ` · Java error: ${v.error}`;
    }
  }
  const lit = r.frames.some((f) => /[1-9a-f]/.test(f));
  results.push({ bin: j.bin, cfg: j.cfg, status, detail, lit, jsErrors: r.errors.length, javaError: v && v.error });
  if (opts.verbose && status !== 'exact') console.log(`  ${status.padEnd(9)} ${j.bin} [${j.cfg}] ${detail}`);
}

const byPattern = new Map();
for (const r of results) {
  if (!byPattern.has(r.bin)) byPattern.set(r.bin, []);
  byPattern.get(r.bin).push(r);
}
const summary = [];
for (const [bin, rs] of byPattern) {
  let worst = 'exact';
  for (const r of rs) if (RANK[r.status] > RANK[worst]) worst = r.status;
  summary.push({ bin, worst, rs, lit: rs.some((r) => r.lit) });
}
const count = (s) => summary.filter((x) => x.worst === s).length;
const nExact = count('exact'), nClose = count('close'), nRef = count('ref-fails'), nMis = count('mismatch');
const nPass = nExact + nClose;
const pct = (n) => (100 * n / summary.length).toFixed(1) + '%';
const jobCount = (s) => results.filter((r) => r.status === s).length;
const litCount = summary.filter((s) => s.lit).length;

console.log('');
console.log(`patterns: ${summary.length}   renders: ${results.length}`);
console.log(`  exact          ${String(nExact).padStart(4)}  ${pct(nExact)}`);
console.log(`  within ±${opts.tolerance}      ${String(nClose).padStart(4)}  ${pct(nClose)}`);
console.log(`  mismatch       ${String(nMis).padStart(4)}  ${pct(nMis)}`);
console.log(`  JS VM fails    ${String(nRef).padStart(4)}  ${pct(nRef)}`);
console.log(`  → matching the JS VM: ${nPass}/${summary.length} (${pct(nPass)})`);
console.log(`  (${litCount} patterns lit at least one pixel in some render — the rest compare black to black)`);

let notes = {};
const notesPath = path.join(repo, 'scripts/pb-conformance-notes.json');
if (fs.existsSync(notesPath)) notes = JSON.parse(fs.readFileSync(notesPath, 'utf8'));
const noteFor = (bin) => {
  if (notes[bin]) return notes[bin];
  for (const [k, v] of Object.entries(notes)) if (k.startsWith('/') && new RegExp(k.slice(1, -1)).test(bin)) return v;
  return '';
};

const bad = summary.filter((s) => s.worst !== 'exact').sort((a, b) => RANK[b.worst] - RANK[a.worst] || a.bin.localeCompare(b.bin));
if (bad.length) {
  console.log('\nnot exact:');
  for (const s of bad) {
    const cfgs = s.rs.filter((r) => r.status !== 'exact').map((r) => `${r.cfg}: ${r.detail}`).join(' | ');
    console.log(`  ${s.worst.padEnd(9)} ${s.bin}  —  ${cfgs}`);
  }
}

if (opts.doc) {
  const esc = (t) => String(t).replace(/\|/g, '\\|').replace(/\n/g, ' ');
  let rev = 'unknown';
  try { rev = execFileSync('git', ['-C', staff, 'rev-parse', '--short', 'HEAD'], { encoding: 'utf8' }).trim(); } catch (e) { /* */ }
  const L = [];
  L.push('# Pixelblaze VM — conformance against the JS VM', '');
  L.push('Generated by `just pb-conformance` (`scripts/pb-conformance.mjs`). Do not edit by hand —');
  L.push('explanations for individual patterns live in `scripts/pb-conformance-notes.json`.', '');
  L.push(`- Library: ${catalog.origin}`);
  L.push(`- Reference: staff-infection@${rev}, \`PatternEngine.loadBytecode\` (pb-vm.js) under Node ${process.version}`);
  const jv = (spawnSync('java', ['-version'], { encoding: 'utf8' }).stderr || '').split('\n')[0].trim();
  L.push('- Subject: `org.iqe.pb.PbRender --jobs` (one JVM), ' + jv);
  L.push(`- Tolerance for "within": ±${opts.tolerance} of 255 per channel. "Exact" is byte-identical frames.`, '');
  L.push('## What is rendered', '');
  L.push('Every render is ' + opts.frames + ' frames; `Math.random` is mulberry32 with the same seed on both sides, and the');
  L.push('wall clock is pinned. Each pattern gets:', '');
  L.push('| config | pixels | map | when |');
  L.push('| --- | --- | --- | --- |');
  L.push('| `strip24` | 24 | `strip` fixture (a 2D map) | always; frames 33 ms apart |');
  L.push('| `nomap24` | 24 | none | always |');
  L.push('| `late` | 24 | `strip` | always; frames 1.7 s apart |');
  L.push('| `grid8x6` | 48 | 8×6 zigzag grid | exports render2D or render3D |');
  L.push('| `cube3` | 27 | 3×3×3 cube | exports render3D |');
  L.push('| `audio` | 24 | `strip` | exports a sensor audio var; non-zero `frequencyData[32]`, energyAverage, maxFrequency, maxFrequencyMagnitude pushed before every frame |');
  L.push('| `controls` | 24 | `strip` | exports sliders / toggles / inputNumbers; sliders set to 0.3, toggles to 1, inputNumbers to 2 |');
  L.push('', '## Totals', '');
  L.push('| | patterns | share |');
  L.push('| --- | ---: | ---: |');
  L.push(`| exact (every render byte-identical) | ${nExact} | ${pct(nExact)} |`);
  L.push(`| within ±${opts.tolerance} | ${nClose} | ${pct(nClose)} |`);
  L.push(`| **matching the JS VM** | **${nPass}** | **${pct(nPass)}** |`);
  L.push(`| mismatch | ${nMis} | ${pct(nMis)} |`);
  L.push(`| JS VM cannot run it (nothing to compare against) | ${nRef} | ${pct(nRef)} |`);
  L.push(`| total | ${summary.length} | |`, '');
  L.push(`Renders: ${results.length} — ${jobCount('exact')} exact, ${jobCount('close')} within tolerance, ${jobCount('mismatch')} mismatched, ${jobCount('ref-fails')} where the reference failed.`, '');
  L.push(`${litCount} of ${summary.length} patterns lit at least one pixel in at least one render; the others`);
  L.push('compare black frames to black frames here (typically audio patterns waiting for sound, or');
  L.push('patterns that fade in over more than the few frames rendered).', '');
  const section = (title, status, intro) => {
    const rows = bad.filter((s) => s.worst === status);
    L.push(`## ${title} (${rows.length})`, '');
    if (!rows.length) { L.push('None.', ''); return; }
    if (intro) L.push(intro, '');
    L.push('| pattern | renders affected | why |');
    L.push('| --- | --- | --- |');
    for (const s of rows) {
      const cfgs = s.rs.filter((r) => r.status !== 'exact').map((r) => `\`${r.cfg}\`: ${esc(r.detail)}`).join('<br>');
      L.push(`| ${esc(s.bin)} | ${cfgs} | ${esc(noteFor(s.bin))} |`);
    }
    L.push('');
  };
  section('Mismatches', 'mismatch', '');
  section('Patterns the JS VM cannot run', 'ref-fails',
    'The reference throws, so there is nothing to diff. Where the Java VM renders these, it is doing something the JS VM does not implement (see "Deviations" in `docs/PIXELBLAZE-VM.md`).');
  section(`Within ±${opts.tolerance} but not exact`, 'close', '');
  const faulting = summary.filter((s) => s.worst === 'exact' && s.rs.some((r) => r.jsErrors || r.javaError));
  L.push(`## Matching frames, with a runtime error reported (${faulting.length})`, '');
  if (faulting.length) {
    L.push('Identical frames, but at least one VM reported a pattern fault while producing them.', '');
    L.push('| pattern | JS VM | Java VM | why |');
    L.push('| --- | --- | --- | --- |');
    for (const s of faulting) {
      const rj = s.rs.find((x) => x.jsErrors), rv = s.rs.find((x) => x.javaError);
      const jsMsg = rj ? ref.get(s.bin + '\u0001' + rj.cfg).errors[0] : '—';
      L.push(`| ${esc(s.bin)} | ${esc(jsMsg)} | ${esc(rv ? rv.javaError : '—')} | ${esc(noteFor(s.bin))} |`);
    }
    L.push('');
  } else L.push('None.', '');
  const dark = summary.filter((s) => !s.lit).map((s) => s.bin).sort();
  L.push(`## Compared black-to-black only (${dark.length})`, '');
  if (dark.length) {
    L.push('No render of these lit a pixel on either side, so agreement here says little about them:', '');
    L.push(dark.map((b) => '`' + b + '`').join(', '), '');
  }
  fs.writeFileSync(path.join(repo, 'docs/pb-vm-conformance.md'), L.join('\n'));
  console.log('\nwrote docs/pb-vm-conformance.md');
}

// ── golden fixtures for the JUnit suite ──────────────────────────────────────────
// Reference frames only — never Java's own output — so the test pins Java to the JS VM.
const GOLDEN = {
  'KITT.bin': ['nomap24'],
  '0JG-2D_Spiral_Twirls.bin': ['grid8x6'],
  'Blue_Holiday_Candle2d.bin': ['grid8x6', 'nomap24'],          // random + arraySortBy with a non-ordering comparator
  'Perlin-Simplex_Noise_2D.bin': ['grid8x6', 'controls'],       // perlin, setPalette / paint
  'Coral_Plasma.bin': ['cube3'],                                // render3D, transforms
  'sound_-_spectromatrix_optim.bin': ['audio'],                 // frequencyData pushed in
  'Utility-_Palettes.bin': ['strip24', 'late'],                 // palettes, arrays of arrays
  'Doom_Fire_v2.0_2D.bin': ['grid8x6'],                         // pickers fired at load, per-frame state
  'firework_nova.bin': ['cube3', 'late'],
  '1D_Aurora_Borealis.bin': ['strip24'],
};
if (opts.golden) {
  if (opts.only || opts.frames !== 6) { console.error('--golden needs the full default run'); process.exit(2); }
  const out = [];
  for (const j of jobs) {
    if (!(GOLDEN[j.bin] || []).includes(j.cfg)) continue;
    const r = ref.get(j.id);
    if (r.crash || r.loadError) { console.error(`golden: reference failed on ${j.bin} [${j.cfg}]`); process.exit(1); }
    if (!r.frames.some((f) => /[1-9a-f]/.test(f))) { console.error(`golden: ${j.bin} [${j.cfg}] is all black in the reference — pick another render`); process.exit(1); }
    out.push({ bin: j.bin, cfg: j.cfg, pixels: j.pixels, map: j.map, frames: j.frames, seed: j.seed, start: j.start,
      step: j.step, clock: CLOCK_MS, freq: j.freq, vars: j.vars, controls: j.controls, hex: r.frames });
  }
  const want = Object.values(GOLDEN).reduce((n, c) => n + c.length, 0);
  if (out.length !== want) { console.error(`golden: expected ${want} renders, found ${out.length} — a pattern or config is missing`); process.exit(1); }
  const gp = path.join(repo, 'src/test/resources/pixelblaze/golden.json');
  fs.mkdirSync(path.dirname(gp), { recursive: true });
  fs.writeFileSync(gp, JSON.stringify({ note: 'Frames from staff-infection\'s JS VM (node scripts/pb-conformance.mjs --golden). Do not edit.', reference: catalog.origin, renders: out }, null, 1) + '\n');
  console.log(`wrote ${path.relative(repo, gp)} (${out.length} renders)`);
}

fs.rmSync(work, { recursive: true, force: true });
if (100 * nPass / summary.length < opts.minPass) {
  console.error(`\nFAIL: ${pct(nPass)} of patterns match, below the ${opts.minPass}% bar`);
  process.exit(1);
}
