#!/usr/bin/env node
// Tests the play-along tools with synthesized audio and a fake phone. Run: node tools/playalong/test/run_tests.mjs
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { after, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { KNOWN_CHORDS, exportChart, probe, readChart, validateChart } from '../lib.mjs';

const TEST = path.dirname(fileURLToPath(import.meta.url));
const TOOLS = path.dirname(TEST);
const REPO = path.resolve(TOOLS, '../..');
const EXAMPLE = path.join(TOOLS, 'examples/campfire_cadence.json');
const PYTHON = process.env.PLAYALONG_PYTHON || 'python3';
const example = readChart(EXAMPLE);

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'playalong-test-'));
after(() => fs.rmSync(tmp, { recursive: true, force: true }));
const at = (...p) => path.join(tmp, ...p);

function sh(cmd, args, env = {}) {
  const r = spawnSync(cmd, args, {
    encoding: 'utf8',
    env: { ...process.env, PYTHONDONTWRITEBYTECODE: '1', FRETWISE_PLAYALONG_HOME: at('home'), ...env },
  });
  return { code: r.status, out: r.stdout + r.stderr, stdout: r.stdout };
}
const cli = (...args) => sh('node', [path.join(TOOLS, 'playalong.mjs'), ...args]);
const ok = r => { assert.equal(r.code, 0, r.out); return r; };
const fails = (r, pattern) => { assert.notEqual(r.code, 0, r.out); assert.match(r.out, pattern); };
const write = (name, data) => {
  fs.writeFileSync(at(name), typeof data === 'string' ? data : JSON.stringify(data));
  return at(name);
};
const leftovers = dir => fs.readdirSync(dir).filter(f => f.startsWith('.playalong-') || f.includes('.tmp.'));

const wav = at('campfire.wav');
ok(sh(PYTHON, [path.join(TEST, 'make_audio.py'), EXAMPLE, wav]));

test('dsp_analyze finds tempo, beat and key', () => {
  const r = JSON.parse(ok(sh(PYTHON, [path.join(TOOLS, 'dsp_analyze.py'), wav, '--json'])).stdout);
  assert.ok(Math.abs(r.bpm - 120) < 0.5, `bpm ${r.bpm}`);
  assert.equal(r.keyEarly[0].key, 'G major');
  const text = ok(sh(PYTHON, [path.join(TOOLS, 'dsp_analyze.py'), wav])).stdout;
  assert.match(text, /Tempo: 1\d\d\.\d+ BPM/);
  assert.match(text, /Estimates only/);
  fails(sh(PYTHON, [path.join(TOOLS, 'dsp_analyze.py'), EXAMPLE]), /can't read/);
});

test('dsp_bar_audit finds the chords and transposes them for a capo', () => {
  const audit = (...args) => ok(sh(PYTHON, [path.join(TOOLS, 'dsp_bar_audit.py'), '--wav', wav, '--bpm', '120', '--phase', '2', ...args])).stdout;
  const chords = (json, key) => JSON.parse(json).bars.map(b => b.halves.map(h => h[key]).join(' '));
  const expected = ['G G', 'Em Em', 'C C', 'D D', 'G G', 'C D', 'G G', 'G G'];
  assert.deepEqual(chords(audit('--json'), 'shape'), expected);
  const capo3 = audit('--json', '--capo', '3');
  assert.deepEqual(chords(capo3, 'chord'), expected);
  assert.deepEqual(chords(capo3, 'shape'), ['E E', 'C#m C#m', 'A A', 'B B', 'E E', 'A B', 'E E', 'E E']);
  const text = audit('--capo', '3');
  assert.match(text, /bar {3}2 .*Em {3}-> C#m/);
  assert.match(text, /not a transcription/);
});

test('analyze writes a draft that must be reviewed before it can be used', () => {
  const work = at('analyze');
  ok(cli('analyze', wav, '--workdir', work, '--title', 'Çampfire: Take 2', '--artist', 'Me'));
  for (const f of ['audio.wav', 'analysis.json', 'analysis.txt', 'bars.json', 'bars.txt']) assert.ok(fs.existsSync(path.join(work, 'dsp', f)), f);
  const file = path.join(work, 'chart.draft.json');
  const draft = readChart(file);
  assert.equal(draft.id, 'campfire_take_2');
  assert.equal(draft.outputFilename, 'Çampfire Take 2 (Play-Along).mp4');
  assert.match(draft._draft.status, /^DRAFT/);
  assert.ok(Math.abs(draft.bar1StartSec - 2) < 0.1, `bar1 ${draft.bar1StartSec}`);
  assert.match(ok(cli('validate', file)).out, /still a draft/);
  fails(cli('export-chart', file, '--out', at('never.json')), /_draft[\s\S]*TODO/);
  fails(cli('analyze', wav, '--workdir', work), /already exists/);
});

test('validate accepts the example and the bundled charts', () => {
  const charts = path.join(REPO, 'app/src/main/assets/charts');
  for (const file of [EXAMPLE, ...fs.readdirSync(charts).map(f => path.join(charts, f))]) ok(cli('validate', file, '--strict-chords'));
});

test('validate rejects broken charts', () => {
  const broken = [
    [{ id: '../../evil' }, /id must/],
    [{ id: undefined }, /id must/],
    [{ artist: ' ' }, /artist/],
    [{ bpm: 0 }, /bpm/],
    [{ durationSec: '18' }, /durationSec/],
    [{ timeSig: '5/4' }, /timeSig/],
    [{ bar1StartSec: -1 }, /bar1StartSec/],
    [{ events: [] }, /events/],
    [{ events: [{ c: 'G', b: 4, n: 4 }, { c: 'C', b: 0, n: 4 }] }, /events\[1\]\.b/],
    [{ events: [{ c: 'G', b: 0, n: 0 }] }, /events\[0\]\.n/],
    [{ events: [null] }, /events\[0\]\.c/],
    [{ beatPoints: [{ t: 0, b: 0 }, { t: 2, b: 4 }, { t: 1, b: 8 }] }, /beatPoints\[2\]/],
    ...['../x.mp4', 'a/b.mp4', 'a\\b.mp4', 'x.mkv', '.mp4', 'what?.mp4', ''].map(f => [{ outputFilename: f }, /outputFilename/]),
  ];
  for (const [change, pattern] of broken) {
    assert.match(validateChart({ ...example, ...change }).errors.join('\n'), pattern, JSON.stringify(change));
  }
  fails(cli('validate', write('evil.json', { ...example, id: '../evil' })), /id must/);
  fails(cli('validate', write('malformed.json', '{')), /Can't read chart/);
});

test('validate warns about chords without a diagram', () => {
  const file = write('chords.json', { ...example, events: [{ c: 'Gadd13', b: 0, n: 4 }] });
  assert.match(ok(cli('validate', file)).out, /warning: Gadd13/);
  fails(cli('validate', file, '--strict-chords'), /error: Gadd13/);
});

test('the chord list matches the app and the video overlay', () => {
  const kotlin = fs.readFileSync(path.join(REPO, 'app/src/main/java/com/celestiallemon/tuner/playalong/ChordLibrary.kt'), 'utf8');
  assert.deepEqual([...kotlin.matchAll(/^ +shape\("([^"]+)"/gm)].map(m => m[1]).sort(), [...KNOWN_CHORDS].sort());
  const overlay = fs.readFileSync(path.join(TOOLS, 'overlay_3a.html'), 'utf8');
  assert.deepEqual([...overlay.matchAll(/^ +'?([^' :]+)'?: *\{ frets/gm)].map(m => m[1]).sort(), [...KNOWN_CHORDS].sort());
});

test('export-chart drops lyrics and local paths', () => {
  const file = write('full.json', {
    ...example, lyrics: [{ startSec: 0, endSec: 1, text: 'la la' }], videoPath: '/home/me/x.mp4', videoLayout: 'square', videoShiftY: 1, ppb: 96,
    events: example.events.map(e => ({ ...e, note: 'private' })),
  });
  ok(cli('export-chart', file, '--out', at('app.json')));
  assert.deepEqual(readChart(at('app.json')), example);
  fails(cli('export-chart', file, '--out', at('app.json')), /already exists/);
  fails(cli('export-chart', file, '--out', file, '--force'), /replace the source/);
});

test('render refuses bad ids, existing videos, short media and broken media, and leaves nothing behind', () => {
  const out = at('refuse');
  fs.mkdirSync(out);
  const render = (chart, ...args) => cli('render', chart, '--media', wav, '--out-dir', out, ...args);
  fails(render(write('evil.json', { ...example, id: '../evil' })), /id must/);
  fails(render(write('long.json', { ...example, durationSec: 60 })), /less than the chart/);
  fails(render(EXAMPLE, '--chrome', '/nonexistent/chrome'), /Chromium not found/);
  fails(render(EXAMPLE, '--chrome', '/bin/false'), /exited at startup/);
  fails(cli('render', EXAMPLE, '--media', write('noise.mp3', 'not audio'), '--out-dir', out), /ffprobe failed/);
  assert.deepEqual(leftovers(out), []);

  const existing = path.join(out, example.outputFilename);
  fs.writeFileSync(existing, 'precious');
  fails(render(EXAMPLE), /already exists/);

  // ffmpeg fails while encoding: the error is reported, and the old video survives even with --force.
  const bin = at('bin');
  fs.mkdirSync(bin);
  fs.writeFileSync(path.join(bin, 'ffmpeg'), '#!/bin/sh\necho "encoder exploded" >&2\nexit 7\n', { mode: 0o755 });
  const short = write('short.json', { ...example, durationSec: 1 });
  fails(sh('node', [path.join(TOOLS, 'render_song.mjs'), short, '--media', wav, '--out-dir', out, '--force'],
    { PATH: `${bin}:${process.env.PATH}` }), /exit code 7[\s\S]*encoder exploded/);
  assert.equal(fs.readFileSync(existing, 'utf8'), 'precious');
  assert.deepEqual(leftovers(out), []);
});

test('an interrupted render cleans up after itself', async () => {
  const out = at('interrupted');
  const child = spawn('node', [path.join(TOOLS, 'render_song.mjs'), EXAMPLE, '--media', wav, '--out-dir', out], { stdio: 'ignore' });
  const exited = new Promise(r => child.once('exit', r));
  const rendering = () => leftovers(out).some(d => fs.existsSync(path.join(out, d, 'frames/f_00005.png')));
  for (let i = 0; !(fs.existsSync(out) && rendering()); i++) {
    assert.ok(i < 300 && child.exitCode === null, 'rendering never started');
    await new Promise(r => setTimeout(r, 100));
  }
  child.kill('SIGTERM');
  assert.equal(await exited, 1);
  assert.deepEqual(fs.readdirSync(out), ['qa']);
});

const rendered = at('out', example.outputFilename);

test('renders the example from audio only', () => {
  ok(cli('render', EXAMPLE, '--media', wav, '--out-dir', at('out')));
  const media = probe(rendered);
  assert.ok(media.hasVideo && media.hasAudio && Math.abs(media.durationSec - 18) < 0.2, JSON.stringify(media));
  for (const tag of ['early', 'mid', 'late']) assert.ok(fs.statSync(at('out/qa/campfire_cadence', `campfire_cadence_${tag}.jpg`)).size > 10_000);
  assert.deepEqual(leftovers(at('out')), []);

  ok(cli('validate', EXAMPLE, '--media', rendered));
  const renamed = at('Other.mp4');
  fs.copyFileSync(rendered, renamed);
  fails(cli('validate', EXAMPLE, '--media', renamed), /outputFilename/);
  fails(cli('validate', write('longer.json', { ...example, durationSec: 60 }), '--media', rendered), /lasts 18/);
});

test('renders over a video in every layout', () => {
  for (const videoLayout of ['widescreen', 'square', 'full_noshift']) {
    const chart = write('layout.json', { ...example, durationSec: 1, outputFilename: `${videoLayout}.mp4`, videoLayout, videoPath: rendered });
    ok(cli('render', chart, '--out-dir', at('layouts')));
    assert.ok(probe(at('layouts', `${videoLayout}.mp4`)).hasVideo);
  }
});

test('push copies one song, and refuses anything risky', () => {
  const phone = at('phone');
  const videos = path.join(phone, 'sdcard/Android/data/com.celestiallemon.tuner/files/videos');
  fs.mkdirSync(phone);
  const env = { ADB: path.join(TEST, 'mock_adb.sh'), MOCK_PHONE: phone };
  const push = (args = [], extra = {}) => sh('node', [path.join(TOOLS, 'playalong.mjs'), 'push', EXAMPLE, rendered, ...args], { ...env, ...extra });

  fails(push([], { ADB: '/nonexistent/adb' }), /adb not found/);
  fails(push([], { MOCK_DEVICES: '' }), /no device/);
  fails(push([], { MOCK_DEVICES: 'PIXEL\\tunauthorized\\n' }), /unauthorized/);
  fails(push([], { MOCK_DEVICES: 'PIXEL\\toffline\\n' }), /offline/);
  const two = { MOCK_DEVICES: 'OTHER\\tdevice\\nPIXEL\\tdevice\\n' };
  fails(push([], two), /several devices/);
  fails(push(['--serial', 'PIX'], two), /not connected/);
  fails(push([], { MOCK_NO_APP: '1' }), /not installed/);
  assert.match(ok(push(['--dry-run', '--serial', 'PIXEL'], two)).out, /Dry run/);
  fails(push([], { MOCK_TRUNCATE: '1' }), /not copied completely/);
  assert.deepEqual(fs.existsSync(videos) ? fs.readdirSync(videos) : [], []);

  assert.match(ok(push()).out, /Sync play-along songs/);
  assert.deepEqual(fs.readdirSync(videos).sort(), [example.outputFilename, 'campfire_cadence.json'].sort());
  assert.deepEqual(readChart(path.join(videos, 'campfire_cadence.json')), exportChart(example));
  fails(push(), /already on the phone/);
  fails(push(['--dry-run']), /already on the phone/);
  ok(push(['--force']));
  const calls = fs.readFileSync(path.join(phone, 'calls.log'), 'utf8');
  assert.doesNotMatch(calls, /install|repertoire|'rm'(?!.*\.part)/);

  fails(sh('node', [path.join(TOOLS, 'playalong.mjs'), 'push', write('mine.json', { ...example, id: 'mine' }), rendered], env), /built into the app/);
  const direct = chart => sh('bash', [path.join(TOOLS, 'push_song.sh'), '--chart', chart, '--video', rendered, '--dry-run'], env);
  fails(direct(write('wrong_name.json', exportChart(example))), /must be named/);
  fails(direct(write('campfire_cadence.json', { ...example, lyrics: [] })), /export-chart/);
});

test('--check-apk compares signing certificates', () => {
  const bin = at('sdkbin');
  fs.mkdirSync(bin);
  fs.writeFileSync(path.join(bin, 'apksigner'), '#!/bin/sh\necho "Signer #1 certificate SHA-256 digest: $(cat "$3")"\n', { mode: 0o755 });
  const apk = write('new.apk', 'aaaa');
  const check = cert => sh('bash', [path.join(TOOLS, 'push_song.sh'), '--check-apk', apk],
    { ADB: path.join(TEST, 'mock_adb.sh'), MOCK_PHONE: at('phone'), PATH: `${bin}:${process.env.PATH}`, MOCK_INSTALLED_CERT: cert });
  assert.match(ok(check('aaaa')).out, /matches/);
  const differs = check('bbbb');
  assert.equal(differs.code, 3);
  assert.match(differs.out, /MISMATCH[\s\S]*Export backup/);
});
