#!/usr/bin/env node
// Regenerate the Pixelblaze pattern bundle that ships inside the iqe jar:
//
//   src/main/resources/pixelblaze/vm/library.zip
//     catalog.json     trimmed from staff-infection's src/patterns/index.json
//     bin/*.bin        staff-infection's compiled/bin, canonical patterns only
//
// Usage:  node scripts/pb-sync-library.mjs [--staff DIR] [--out FILE] [--check]
//   --staff DIR   staff-infection checkout (default $STAFF_INFECTION, else ../staff-infection)
//   --out FILE    bundle to write (default src/main/resources/pixelblaze/vm/library.zip)
//   --check       write nothing; exit 1 if the bundle on disk is out of date
//
// The zip is deterministic (sorted entries, fixed timestamps), so it only changes
// when the library does.

import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

function parseArgs(argv) {
  const o = { staff: process.env.STAFF_INFECTION || path.join(repo, '..', 'staff-infection'),
    out: path.join(repo, 'src/main/resources/pixelblaze/vm/library.zip'), check: false, help: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--staff') o.staff = argv[++i];
    else if (a === '--out') o.out = argv[++i];
    else if (a === '--check') o.check = true;
    else if (a === '-h' || a === '--help') o.help = true;
    else { console.error('unknown argument: ' + a); process.exit(2); }
  }
  return o;
}

const KEEP = ['name', 'file', 'source', 'group', 'dimensions', 'features', 'controls', 'exportVars',
  'description', 'verdict', 'reactsToAudio', 'votes', 'downloads', 'bin'];

// ── minimal deterministic zip writer ────────────────────────────────────────────
function zip(entries) {
  const DOS_TIME = 0, DOS_DATE = (2000 - 1980) << 9 | 1 << 5 | 1;   // 2000-01-01 00:00
  const parts = [], central = [];
  let offset = 0;
  for (const { name, data } of entries) {
    const nameBuf = Buffer.from(name, 'utf8');
    const deflated = zlib.deflateRawSync(data, { level: 9 });
    const useDeflate = deflated.length < data.length;
    const body = useDeflate ? deflated : data;
    const crc = zlib.crc32(data);
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0x0800, 6);                 // UTF-8 names
    local.writeUInt16LE(useDeflate ? 8 : 0, 8);
    local.writeUInt16LE(DOS_TIME, 10);
    local.writeUInt16LE(DOS_DATE, 12);
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(body.length, 18);
    local.writeUInt32LE(data.length, 22);
    local.writeUInt16LE(nameBuf.length, 26);
    local.writeUInt16LE(0, 28);
    parts.push(local, nameBuf, body);
    const cen = Buffer.alloc(46);
    cen.writeUInt32LE(0x02014b50, 0);
    cen.writeUInt16LE(20, 4);
    cen.writeUInt16LE(20, 6);
    cen.writeUInt16LE(0x0800, 8);
    cen.writeUInt16LE(useDeflate ? 8 : 0, 10);
    cen.writeUInt16LE(DOS_TIME, 12);
    cen.writeUInt16LE(DOS_DATE, 14);
    cen.writeUInt32LE(crc, 16);
    cen.writeUInt32LE(body.length, 20);
    cen.writeUInt32LE(data.length, 24);
    cen.writeUInt16LE(nameBuf.length, 28);
    cen.writeUInt32LE(offset, 42);
    central.push(cen, nameBuf);
    offset += 30 + nameBuf.length + body.length;
  }
  const cenBuf = Buffer.concat(central);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(cenBuf.length, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...parts, cenBuf, end]);
}

function main() {
  const o = parseArgs(process.argv.slice(2));
  if (o.help) {
    console.log(fs.readFileSync(fileURLToPath(import.meta.url), 'utf8').split('\n')
      .filter((l) => l.startsWith('//')).map((l) => l.slice(3)).join('\n'));
    return;
  }
  const staff = path.resolve(o.staff);
  const indexPath = path.join(staff, 'src/patterns/index.json');
  const binDir = path.join(staff, 'compiled/bin');
  if (!fs.existsSync(indexPath) || !fs.existsSync(binDir)) {
    console.error(`not a staff-infection checkout: ${staff}\n  (set STAFF_INFECTION or pass --staff DIR)`);
    process.exit(2);
  }
  const index = JSON.parse(fs.readFileSync(indexPath, 'utf8'));
  const all = Array.isArray(index) ? index : index.patterns;

  const patterns = [], missing = [], seen = new Set();
  for (const p of all) {
    if (!p.bin || p.duplicateOf) continue;
    if (seen.has(p.bin)) continue;
    if (!fs.existsSync(path.join(binDir, p.bin))) { missing.push(p.bin); continue; }
    seen.add(p.bin);
    const e = {};
    for (const k of KEEP) if (p[k] !== undefined && p[k] !== null) e[k] = p[k];
    patterns.push(e);
  }
  // A catalog entry whose bytecode is absent would be a pattern that silently is not there.
  if (missing.length) {
    console.error(`index.json names ${missing.length} .bin file(s) that are not in compiled/bin:\n  ` +
      missing.slice(0, 10).join('\n  ') + '\nRun `just sync` in staff-infection first.');
    process.exit(1);
  }
  patterns.sort((a, b) => (a.bin < b.bin ? -1 : a.bin > b.bin ? 1 : 0));

  let rev = 'unknown';
  try { rev = execFileSync('git', ['-C', staff, 'rev-parse', '--short', 'HEAD'], { encoding: 'utf8' }).trim(); } catch (e) { /* not a git checkout */ }
  const catalog = { format: 1, origin: `staff-infection@${rev} (${patterns.length} patterns)`, patterns };

  const entries = [{ name: 'catalog.json', data: Buffer.from(JSON.stringify(catalog), 'utf8') }];
  let binBytes = 0;
  for (const p of patterns) {
    const data = fs.readFileSync(path.join(binDir, p.bin));
    binBytes += data.length;
    entries.push({ name: 'bin/' + p.bin, data });
  }
  const buf = zip(entries);

  const rel = path.relative(repo, o.out);
  const current = fs.existsSync(o.out) ? fs.readFileSync(o.out) : null;
  const same = current && current.equals(buf);
  if (o.check) {
    if (same) { console.log(`${rel} is up to date (${patterns.length} patterns)`); return; }
    console.error(`${rel} is out of date — run \`just pb-sync\``);
    process.exit(1);
  }
  if (!same) {
    fs.mkdirSync(path.dirname(o.out), { recursive: true });
    fs.writeFileSync(o.out, buf);
  }
  console.log(`${same ? 'unchanged' : 'wrote'} ${rel}: ${patterns.length} patterns, ` +
    `${(binBytes / 1024).toFixed(0)} KiB of bytecode → ${(buf.length / 1024).toFixed(0)} KiB zip (${catalog.origin})`);
}

main();
