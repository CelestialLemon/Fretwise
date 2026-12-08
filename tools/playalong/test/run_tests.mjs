#!/usr/bin/env node
// Tests the play-along tools with synthesized audio and a fake phone. Run: node tools/playalong/test/run_tests.mjs
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { after, mock, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { KNOWN_CHORDS, exportChart, probe, readChart, readSongFile, validateChart, writeSongFile } from '../lib.mjs';
import { publishOutputs, publishVideo, withOverlay } from '../render_song.mjs';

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

test('dsp_bar_audit refuses numbers that are not finite', () => {
  const audit = (...args) => sh(PYTHON, [path.join(TOOLS, 'dsp_bar_audit.py'), '--wav', wav, ...args]);
  for (const bad of ['nan', 'inf', '-inf', 'soon']) {
    fails(audit('--bpm=120', `--phase=${bad}`), /--phase: must be a finite number/);
    fails(audit(`--bpm=${bad}`, '--phase=2'), /--bpm: must be a finite number/);
  }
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
    [{ timeSig: ['4/4'] }, /timeSig/],
    [{ bar1StartSec: -1 }, /bar1StartSec/],
    [{ events: [] }, /events/],
    [{ events: [{ c: 'G', b: 4, n: 4 }, { c: 'C', b: 0, n: 4 }] }, /events\[1\]\.b/],
    [{ events: [{ c: 'G', b: 0, n: 0 }] }, /events\[0\]\.n/],
    [{ events: [null] }, /events\[0\]\.c/],
    [{ beatPoints: [{ t: 0, b: 0 }, { t: 2, b: 4 }, { t: 1, b: 8 }] }, /beatPoints\[2\]/],
    // Wrong types that Android would refuse.
    [{ title: 7 }, /title/],
    [{ keyLabel: 7 }, /keyLabel/],
    ...['title', 'artist', 'keyLabel', 'capoLabel', 'timeSig', 'outputFilename'].map(key => [{ [key]: null }, new RegExp(key)]),
    [{ bpm: '120' }, /bpm/],
    [{ events: [{ c: 7, b: 0, n: 4 }] }, /events\[0\]\.c/],
    [{ events: [{ c: 'G', b: '0', n: 4 }] }, /events\[0\]\.b/],
    [{ events: [{ c: 'G', b: 0, n: 4, letRing: 'yes' }] }, /events\[0\]\.letRing/],
    [{ events: [{ c: 'G', b: 0, n: 4, letRing: null }] }, /events\[0\]\.letRing/],
    [{ events: [{ c: 'G', b: 0, n: 4, section: 1 }] }, /events\[0\]\.section/],
    [{ events: [{ c: 'G', b: 0, n: 4, strum: ['ring'] }] }, /events\[0\]\.strum/],
    [{ beatPoints: null }, /beatPoints/],
    [{ beatPoints: [{ t: '0', b: 0 }] }, /beatPoints\[0\]/],
    // Values that would hang the renderer.
    ...[-1, 0, 0.1, 17, '1', null].map(beatsPerDot => [{ beatsPerDot }, /beatsPerDot/]),
    // Practice loops: the app refuses the chart if one is broken.
    [{ loops: {} }, /loops must/],
    [{ loops: [{ chords: ['G'] }] }, /loops\[0\]\.chords/],
    [{ loops: [{ chords: Array(17).fill('G').map((c, i) => (i % 2 ? 'C' : c)) }] }, /loops\[0\]\.chords/],
    [{ loops: [{ chords: ['G', 'G'] }] }, /loops\[0\] needs/],
    [{ loops: [{ chords: ['G', 'F'] }] }, /loops\[0\]: F/],
    [{ loops: [{ chords: ['G', 7] }] }, /loops\[0\]\.chords/],
    [{ loops: [{ name: 3, chords: ['G', 'C'] }] }, /loops\[0\]\.name/],
    ...['../x.mp4', 'a/b.mp4', 'a\\b.mp4', 'x.mkv', '.mp4', 'what?.mp4', ''].map(f => [{ outputFilename: f }, /outputFilename/]),
  ];
  for (const [change, pattern] of broken) {
    assert.match(validateChart({ ...example, ...change }).errors.join('\n'), pattern, JSON.stringify(change));
  }
  fails(cli('validate', write('evil.json', { ...example, id: '../evil' })), /id must/);
  fails(cli('validate', write('malformed.json', '{')), /Can't read chart/);
  const ringing = write('ringing.json', { ...example, events: [{ ...example.events[0], letRing: 'yes' }] });
  fails(cli('validate', ringing), /letRing/);
  fails(cli('export-chart', ringing, '--out', at('never.json')), /letRing/);
  assert.ok(!fs.existsSync(at('never.json')));
});

test('loops reach the app, and a chart without them only gets a warning', () => {
  ok(cli('export-chart', EXAMPLE, '--out', at('loops_app.json')));
  assert.deepEqual(readChart(at('loops_app.json')).loops, example.loops);
  const { errors, warnings } = validateChart({ ...example, loops: undefined });
  assert.deepEqual(errors, []);
  assert.match(warnings.join('\n'), /no loops/);
});

test('section and strum can be null, like in the app', () => {
  const events = [{ c: 'G', b: 0, n: 4, section: null, strum: null }];
  const file = write('nulls.json', { ...example, events, loops: [] });
  ok(cli('validate', file));
  ok(cli('export-chart', file, '--out', at('nulls_app.json')));
  assert.deepEqual(readChart(at('nulls_app.json')).events, events); // ChartImportTest.kt reads such a chart.
});

test('drafts are recognized, but "todo" is also a word in song titles', () => {
  const draft = change => validateChart({ ...example, ...change }).draft.join('\n');
  // The same lists as in ChartImportTest.kt.
  const drafts = ['TODO', 'todo', ' Todo ', '[TODO]', '[todo] name', 'TODO: Song Title', 'Todo: name it', 'TODO (check)', 'todo(check)',
    'TODO - check', 'TODO- check', 'Song TODO'];
  const songs = ['TODO DE TI', 'Todo de Ti', 'todo de ti', 'SOBRE TODO', 'Sobre Todo (Live)', 'TODO DE TI (Live)', 'Método: Uno', 'Todo-Poderoso'];
  for (const title of drafts) assert.match(draft({ title }), /title/, title);
  for (const title of songs) assert.equal(draft({ title }), '', title);
  assert.match(draft({ capoLabel: 'Capo TODO' }), /capoLabel/);
  assert.match(draft({ events: [{ c: 'TODO', b: 0, n: 4 }] }), /events\[0\]\.c/);
});

const EVIL = '<img src=x onerror="window.hacked=1">';

test('validate rejects markup and nonsense in customChords and strumPatterns', () => {
  const frets = ['x', 3, 2, 0, -1, null];
  const slots = [{ dir: 'down', lbl: '1' }, { dir: 'dot', lbl: '&' }, { dir: 'up' }];
  const check = change => validateChart({ ...example, ...change }).errors.join('\n');
  for (const fingers of [undefined, null, [0, 3, 2, '', 't', null]]) assert.equal(check({ customChords: { Cx: { frets, fingers } } }), '');
  assert.equal(check({ customChords: { Cx: { frets, baseFret: 4, barre: { fret: 4, from: 0, to: 5 } } }, strumPatterns: { mine: { cycleBeats: 4, slots } } }), '');

  const badShapes = [
    null, [], {}, { frets: 'x32010' }, { frets: [0, 0, 0] }, { frets: [EVIL, 3, 2, 0, 1, 0] }, { frets: [25, 3, 2, 0, 1, 0] }, { frets: [1.5, 3, 2, 0, 1, 0] },
    ...[[EVIL, 3, 2, 0, 1, 0], [5, 3, 2, 0, 1, 0], [['1'], 3, 2, 0, 1, 0], [1], 'T'].map(fingers => ({ frets, fingers })),
    ...[EVIL, '4', 0, null].map(baseFret => ({ frets, baseFret })),
    ...[EVIL, { fret: EVIL, from: 0, to: 5 }, { fret: 1, from: 0, to: 6 }, { fret: 1, from: 3, to: 1 }].map(barre => ({ frets, barre })),
  ];
  for (const shape of badShapes) assert.match(check({ customChords: { Cx: shape } }), /customChords\["Cx"\]/, JSON.stringify(shape));
  const badPatterns = [
    null, { slots }, { cycleBeats: 0, slots }, { cycleBeats: 4 }, { cycleBeats: 4, slots: [] }, { cycleBeats: 4, slots: [null] },
    { cycleBeats: 4, slots: [{ dir: EVIL }] }, { cycleBeats: 4, slots: [{ dir: 'up', lbl: EVIL }] },
  ];
  for (const pattern of badPatterns) assert.match(check({ strumPatterns: { mine: pattern } }), /strumPatterns\["mine"\]/, JSON.stringify(pattern));
  for (const key of ['customChords', 'strumPatterns']) assert.match(check({ [key]: [] }), new RegExp(`${key} must be`));
  fails(cli('validate', write('hacked.json', { ...example, customChords: { G: { frets, fingers: [EVIL, 0, 0, 0, 0, 0] } } })), /fingers/);
});

test('the overlay shows markup as text, even if it was never validated', async () => {
  const hostile = {
    ...example, title: EVIL, artist: EVIL, keyLabel: EVIL, capoLabel: EVIL, bpm: 120, ppb: EVIL, beatsPerDot: EVIL, timeSig: EVIL,
    events: [
      { c: 'G', b: 0, n: 4, section: EVIL, strum: 'mine' }, { c: EVIL, b: 4, n: 4, strum: EVIL }, { c: 'Am', b: 8, n: 4 },
      { c: 'constructor', b: 12, n: 4, strum: 'constructor' },
    ],
    customChords: {
      G: { frets: [3, 3, 3, 3, 3, 3], fingers: Array(6).fill(EVIL), baseFret: EVIL, barre: { fret: EVIL, from: EVIL, to: EVIL } },
      [EVIL]: { frets: [1, EVIL, 1, 1, 1, 1], fingers: ['<', '"', "'", '&', 'T', 1] },
      Am: { frets: EVIL },
    },
    strumPatterns: { mine: { cycleBeats: 4, slots: [{ dir: EVIL, lbl: EVIL }] } },
    lyrics: [{ startSec: 0, endSec: 60, text: EVIL }, { startSec: 60, endSec: 61, text: EVIL }],
  };
  await withOverlay(hostile, async evaluate => {
    for (const sec of [0.5, 2.5, 4.5, 6.5, 8.5]) {
      await evaluate(`window.renderAtTime(${sec})`);
      assert.equal(await evaluate('document.querySelectorAll("img, [onerror], .ui script").length'), 0, `at ${sec}s`);
    }
    await evaluate('window.renderAtTime(2.5)');
    assert.ok((await evaluate('document.getElementById("diagram").textContent')).startsWith('<i'), 'the fingers are shown as text');
    assert.match(await evaluate('document.getElementById("lyrics").textContent'), /^<img src=x/);
    await new Promise(r => setTimeout(r, 200)); // An injected image would have failed to load by now.
    assert.equal(await evaluate('typeof window.hacked'), 'undefined');
  });
});

test('the overlay survives a bad beatsPerDot, and a stuck page is an error', async () => {
  await withOverlay(example, async evaluate => {
    for (const change of ['beatsPerDot: -1', 'beatsPerDot: 0', 'beatsPerDot: NaN', 'beatsPerDot: 1e-9', 'events: [{ c: "G", b: 0, n: 1e12 }]']) {
      await evaluate(`window.loadSong({ ...${JSON.stringify(example)}, ${change} }); window.renderAtTime(2.5)`);
      const dots = await evaluate('document.querySelectorAll(".seg.active .beat").length');
      assert.ok(dots > 0 && dots <= 256, `${change}: ${dots} dots`);
    }
    await assert.rejects(evaluate('new Promise(() => {})'), /did not answer Runtime\.evaluate within 5s/);
  }, 5000);
});

test('the count-in lasts one bar of the song', async () => {
  await withOverlay(example, async evaluate => {
    for (const [timeSig, beats] of Object.entries({ '2/4': 2, '3/4': 3, '4/4': 4, '6/8': 6 })) {
      // One beat per second, and bar 1 starts after 10 seconds.
      await evaluate(`window.loadSong(${JSON.stringify({ ...example, timeSig, bpm: 60, bar1StartSec: 10 })})`);
      const dots = async beat => {
        await evaluate(`window.renderAtTime(${10 + beat})`);
        return evaluate('[...document.querySelectorAll("#strum .b")].map(b => b.classList.contains("on") ? "X" : "-").join("")');
      };
      assert.equal(await dots(-beats - 0.1), '', `${timeSig}: nothing before the count-in`);
      for (let k = 0; k < beats; k++) {
        assert.equal(await dots(k - beats), '-'.repeat(k) + 'X' + '-'.repeat(beats - 1 - k), `${timeSig}: beat ${k - beats}`);
      }
    }
  });
});

test('validate warns about chords without a diagram', () => {
  const file = write('chords.json', { ...example, events: [{ c: 'Gadd13', b: 0, n: 4 }], loops: [] });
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

test('pack makes the song file the app imports, the same every time', () => {
  // The app's SongPackageTest imports this very file.
  ok(cli('pack', EXAMPLE, '--out', at('example.fretwise')));
  assert.deepEqual(fs.readFileSync(at('example.fretwise')), fs.readFileSync(path.join(TOOLS, 'examples/campfire_cadence.fretwise')));
  assert.deepEqual(readSongFile(at('example.fretwise')), { song: exportChart(example), videoBytes: 0 });
  ok(cli('validate', at('example.fretwise')));
  fails(cli('pack', EXAMPLE, '--out', at('example.fretwise')), /already exists/);
  fails(cli('pack', EXAMPLE, '--out', at('example.zip')), /must end in .fretwise/);
  fails(cli('pack', write('linked.json', { ...example, link: 'javascript:alert(1)' }), '--out', at('linked.fretwise')), /link must be/);
  fails(cli('pack', path.join(REPO, 'app/src/main/assets/charts/mine.json'), '--out', at('mine.fretwise')), /built into the app/);
  fails(cli('pack', EXAMPLE, '--video', write('fake.mp4', 'not a video'), '--out', at('fake.fretwise')), /don't match|ffprobe failed/);
  assert.equal(fs.existsSync(at('fake.fretwise')) || fs.existsSync(at('fake.fretwise.part')), false);
});

test('a song file holds its video unchanged, with checksums any zip tool accepts', () => {
  const video = at('video.bin');
  fs.writeFileSync(video, Buffer.from(Array.from({ length: 3_000_000 }, (_, i) => (i * 31) & 0xff)));
  const linked = { ...example, link: 'https://example.com/campfire' };
  writeSongFile(linked, video, at('with-video.fretwise'));
  assert.deepEqual(readSongFile(at('with-video.fretwise')), { song: exportChart(linked), videoBytes: 3_000_000 });
  const check = `import sys, zipfile
z = zipfile.ZipFile(sys.argv[1])
assert z.testzip() is None and z.namelist() == ['song.json', 'video.mp4'], z.namelist()
assert z.read('video.mp4') == open(sys.argv[2], 'rb').read()`;
  ok(sh(PYTHON, ['-c', check, at('with-video.fretwise'), video]));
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

test('a render whose stills fail publishes nothing, so it can simply be run again', () => {
  const out = at('stills');
  const chart = write('second.json', { ...example, durationSec: 1 });
  const render = (args, env) => sh('node', [path.join(TOOLS, 'render_song.mjs'), chart, '--media', wav, '--out-dir', out, ...args], env);
  fails(render(['--qa-dir', write('not-a-folder', '')]), /Can't write to .*not-a-folder/);
  assert.deepEqual(fs.readdirSync(out), [], 'it fails before rendering');

  const bin = at('stillsbin');
  fs.mkdirSync(bin);
  const real = sh('sh', ['-c', 'command -v ffmpeg']).stdout.trim();
  fs.writeFileSync(path.join(bin, 'ffmpeg'), `#!/bin/sh\ncase "$*" in *_mid.*) echo "no still" >&2; exit 7;; esac\nexec "${real}" "$@"\n`, { mode: 0o755 });
  const qa = path.join(out, 'qa', example.id);
  fs.mkdirSync(qa, { recursive: true });
  fs.writeFileSync(path.join(qa, `${example.id}_early.jpg`), 'old still');
  fails(render([], { PATH: `${bin}:${process.env.PATH}` }), /no still/);
  assert.deepEqual(fs.readdirSync(out), ['qa']);
  assert.deepEqual(fs.readdirSync(qa), [`${example.id}_early.jpg`]);
  assert.equal(fs.readFileSync(path.join(qa, `${example.id}_early.jpg`), 'utf8'), 'old still');

  ok(render([]));
  assert.ok(fs.existsSync(path.join(out, example.outputFilename)));
  assert.deepEqual(fs.readdirSync(qa).sort(), ['early', 'late', 'mid'].map(tag => `${example.id}_${tag}.jpg`));
});

test('a finished video never replaces another one without --force', () => {
  const dir = at('publish');
  fs.mkdirSync(dir);
  const [made, out] = [path.join(dir, 'made.tmp.mp4'), path.join(dir, 'Song.mp4')];
  const publish = force => { fs.writeFileSync(made, 'new'); publishVideo(made, out, force); };
  const files = () => Object.fromEntries(fs.readdirSync(dir).map(f => [f, fs.readFileSync(path.join(dir, f), 'utf8')]));
  for (const code of [null, 'EPERM', 'EXDEV', 'ENOTSUP']) { // null: this file system has hard links.
    if (code) mock.method(fs, 'linkSync', () => { throw Object.assign(new Error(code), { code }); });
    fs.writeFileSync(out, 'theirs');
    assert.throws(() => publish(false), /Song\.mp4 already exists\. Pass --force/);
    assert.deepEqual(files(), { 'Song.mp4': 'theirs' }, code);
    fs.rmSync(out);
    publish(false);
    assert.deepEqual(files(), { 'Song.mp4': 'new' }, code);
    mock.restoreAll();
  }
  fs.writeFileSync(out, 'theirs');
  publish(true);
  assert.deepEqual(files(), { 'Song.mp4': 'new' });
});

test('a concurrent --force render cannot interleave with an active publish or corrupt its rollback', () => {
  const dir = at('publish-lock');
  fs.mkdirSync(dir);
  const out = path.join(dir, 'Song.mp4');
  const makePair = (prefix, label) => {
    const tmpOut = path.join(dir, `${prefix}.tmp.mp4`);
    const tmpStill = path.join(dir, `${prefix}_early.tmp.jpg`);
    const fileStill = path.join(dir, 'early.jpg');
    fs.writeFileSync(tmpOut, `${label}-video`);
    fs.writeFileSync(tmpStill, `${label}-still`);
    return { tmpOut, stills: [{ tmp: tmpStill, file: fileStill }], fileStill };
  };

  // Case 1: While render 1 is between video publish and still rename, a --force render is blocked.
  const first = makePair('first', 'first');
  const second = makePair('second', 'second');
  const realRename = fs.renameSync;
  let injected = false;
  mock.method(fs, 'renameSync', (src, dst) => {
    if (!injected && src === first.stills[0].tmp) {
      injected = true;
      assert.throws(() => publishOutputs(second.tmpOut, out, second.stills, true), /Another render is publishing/);
    }
    return realRename(src, dst);
  });
  try {
    publishOutputs(first.tmpOut, out, first.stills, false);
  } finally {
    mock.restoreAll();
  }
  assert.equal(injected, true);
  assert.equal(fs.readFileSync(out, 'utf8'), 'first-video');
  assert.equal(fs.readFileSync(first.fileStill, 'utf8'), 'first-still');
  assert.ok(!fs.existsSync(path.join(dir, '.Song.mp4.publish.lock')));

  // Case 2: If render 1 fails during still rename, rollback removes only render 1's video and releases the lock.
  fs.rmSync(out);
  fs.rmSync(first.fileStill);
  const broken = makePair('broken', 'broken');
  mock.method(fs, 'renameSync', () => {
    throw Object.assign(new Error('disk full'), { code: 'ENOSPC' });
  });
  try {
    assert.throws(() => publishOutputs(broken.tmpOut, out, broken.stills, false), /disk full/);
  } finally {
    mock.restoreAll();
  }
  assert.ok(!fs.existsSync(out));
  assert.ok(!fs.existsSync(path.join(dir, '.Song.mp4.publish.lock')));
  // Subsequent publish succeeds cleanly.
  const afterFail = makePair('after', 'after');
  publishOutputs(afterFail.tmpOut, out, afterFail.stills, false);
  assert.equal(fs.readFileSync(out, 'utf8'), 'after-video');
  assert.equal(fs.readFileSync(afterFail.fileStill, 'utf8'), 'after-still');
});

test('a render that another one overtakes leaves its video and stills alone', () => {
  const out = at('overtaken');
  const qa = path.join(out, 'qa', example.id);
  const bin = at('overtakenbin');
  fs.mkdirSync(qa, { recursive: true });
  fs.mkdirSync(bin);
  const still = path.join(qa, `${example.id}_early.jpg`);
  fs.writeFileSync(still, 'their still');
  const real = sh('sh', ['-c', 'command -v ffmpeg']).stdout.trim();
  // The other render finishes while this one makes its last still.
  fs.writeFileSync(path.join(bin, 'ffmpeg'), `#!/bin/sh\ncase "$*" in *_late.*) printf theirs > "${path.join(out, example.outputFilename)}";; esac\nexec "${real}" "$@"\n`, { mode: 0o755 });
  const chart = write('overtaken.json', { ...example, durationSec: 1 });
  fails(sh('node', [path.join(TOOLS, 'render_song.mjs'), chart, '--media', wav, '--out-dir', out], { PATH: `${bin}:${process.env.PATH}` }), /already exists/);
  assert.equal(fs.readFileSync(path.join(out, example.outputFilename), 'utf8'), 'theirs');
  assert.equal(fs.readFileSync(still, 'utf8'), 'their still');
  assert.deepEqual([...leftovers(out), ...leftovers(qa)], []);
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
  assert.match(ok(push(['--dry-run', '--serial', 'PIXEL'], two)).out, /Dry run[\s\S]*build that can import charts/);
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

const VIDEOS = 'sdcard/Android/data/com.celestiallemon.tuner/files/videos';

/**
 * A fake phone with these files; a null is a folder. Its mv and mkdir first run `beforeMv` and `beforeMkdir`: shell code,
 * in which $* are the command's arguments.
 */
function fakePhone(name, files, beforeMv = '', beforeMkdir = '') {
  const phone = at(name);
  const videos = path.join(phone, VIDEOS);
  fs.mkdirSync(videos, { recursive: true });
  for (const [file, text] of Object.entries(files)) {
    if (text === null) fs.mkdirSync(path.join(videos, file));
    else fs.writeFileSync(path.join(videos, file), text);
  }
  fs.mkdirSync(path.join(phone, 'bin'));
  for (const [command, before] of Object.entries({ mv: beforeMv, mkdir: beforeMkdir })) {
    const real = sh('sh', ['-c', `command -v ${command}`]).stdout.trim();
    fs.writeFileSync(path.join(phone, 'bin', command), `#!/bin/sh\ncd "${videos}"\n${before}\nexec "${real}" "$@"\n`, { mode: 0o755 });
  }
  return {
    env: { ADB: path.join(TEST, 'mock_adb.sh'), MOCK_PHONE: phone, PATH: `${phone}/bin:${process.env.PATH}` },
    files: () => Object.fromEntries(fs.readdirSync(videos, { recursive: true, withFileTypes: true })
      .map(f => [path.relative(videos, path.join(f.parentPath, f.name)), f.isDirectory() ? null : fs.readFileSync(path.join(f.parentPath, f.name), 'utf8')])),
  };
}

test('push leaves the phone as it was if it cannot put both files in place', () => {
  const video = example.outputFilename;
  const chart = 'campfire_cadence.json';
  const old = { [video]: 'old video', [chart]: 'old chart' };
  const failOn = pattern => `case "$*" in ${pattern}) echo "mv: no" >&2; exit 1;; esac`;
  // What's on the phone, what happens when a file is moved into place, and what's there afterwards.
  const cases = {
    'a video appears just before': [{}, `case "$*" in *.mp4.part*) echo theirs > "${video}";; esac`, [], { [video]: 'theirs\n' }],
    'a chart appears just before': [{}, `case "$*" in *.json.part*) echo theirs > ${chart};; esac`, [], { [chart]: 'theirs\n' }],
    'the chart fails': [{}, failOn('*.json.part*'), [], {}],
    'the chart fails, replacing both': [old, failOn('*.json.part*'), ['--force'], old],
    'the chart fails, replacing nothing': [{}, failOn('*.json.part*'), ['--force'], {}],
    'the video fails, replacing both': [old, failOn('*.mp4.part*'), ['--force'], old],
    'the old video cannot be set aside': [old, failOn('*.mp4.old*'), ['--force'], old],
  };
  Object.entries(cases).forEach(([name, [before, beforeMv, flags, after]], i) => {
    const phone = fakePhone(`rollback${i}`, before, beforeMv);
    fails(sh('node', [path.join(TOOLS, 'playalong.mjs'), 'push', EXAMPLE, rendered, ...flags], phone.env), /could not put/);
    assert.deepEqual(phone.files(), after, name);
  });

  const phone = fakePhone('replaced', old);
  ok(sh('node', [path.join(TOOLS, 'playalong.mjs'), 'push', EXAMPLE, rendered, '--force'], phone.env));
  assert.deepEqual(Object.keys(phone.files()).sort(), [video, chart].sort(), 'the backup is gone');
  assert.ok(!Object.values(phone.files()).some(text => text.startsWith('old')));
});

const LOCK = '.fretwise_push.lock';
const pushExample = (phone, ...flags) => sh('node', [path.join(TOOLS, 'playalong.mjs'), 'push', EXAMPLE, rendered, ...flags], phone.env);

/** Runs push_videos.sh on a folder that holds `video`. */
function pushFolder(phone, video, ...flags) {
  fs.mkdirSync(at('folder'), { recursive: true });
  fs.writeFileSync(at('folder', video), 'new');
  return sh('bash', [path.join(REPO, 'scripts/push_videos.sh'), at('folder'), ...flags], phone.env);
}

test('only one push at a time can put files in place', () => {
  const video = example.outputFilename;
  for (const [i, files] of [{}, { [video]: 'old video', 'campfire_cadence.json': 'old chart' }].entries()) {
    const phone = fakePhone(`locked${i}`, { ...files, [LOCK]: null });
    for (const push of [pushExample, (...args) => pushFolder(args[0], video, ...args.slice(1))]) {
      const r = push(phone, ...(i ? ['--force'] : []));
      fails(r, /Is another push running\?.*\/files\/videos\/\.fretwise_push\.lock/);
      assert.doesNotMatch(r.out, /published|Copied/);
      assert.deepEqual(phone.files(), { ...files, [LOCK]: null }, 'nothing changed, and the lock is still theirs');
    }
  }

  // The lock is held whenever a file is moved, and released afterwards. `rollback` above checks that for failures.
  const phone = fakePhone('locking', {}, `[ -d ${LOCK} ] || exit 1`);
  ok(pushExample(phone));
  assert.deepEqual(Object.keys(phone.files()).sort(), [video, 'campfire_cadence.json'].sort());
});

test('a folder where a file should go is never moved, filled or replaced', () => {
  const video = example.outputFilename;
  let i = 0;
  for (const name of [video, 'campfire_cadence.json']) {
    for (const flags of [[], ['--force']]) {
      const pushes = name === video ? [pushExample, (phone, ...args) => pushFolder(phone, video, ...args)] : [pushExample];
      for (const push of pushes) {
        const old = flags.length && name !== video ? { [video]: 'old video' } : {};
        // The folder is there from the start, or appears only after the first check.
        const early = fakePhone(`folder${i++}`, { ...old, [name]: null, [`${name}/theirs.txt`]: 'theirs' });
        const late = fakePhone(`folder${i++}`, old, '', `case "$*" in *${LOCK}) /bin/mkdir "${name}"; echo theirs > "${name}/theirs.txt";; esac`);
        for (const [phone, text] of [[early, 'theirs'], [late, 'theirs\n']]) {
          const r = push(phone, ...flags);
          fails(r, /is a folder/);
          assert.doesNotMatch(r.out, /published|Copied/);
          assert.deepEqual(phone.files(), { ...old, [name]: null, [`${name}/theirs.txt`]: text });
        }
      }
    }
  }
});

test("push never touches an earlier run's backup, even with the same process id", () => {
  const phone = fakePhone('stale', {}, 'case "$*" in *.json.part*) exit 1;; esac');
  const videos = path.join(at('stale'), VIDEOS);
  const chart = write('campfire_cadence.json', exportChart(example));
  // `exec` keeps the process id, so this is the backup that a run with this id would have left behind.
  const push = (...flags) => sh('sh', ['-c', 'echo precious > "$1/.push-$$.mp4.old"; shift; exec bash "$@"', 'sh', videos,
    path.join(TOOLS, 'push_song.sh'), '--chart', chart, '--video', rendered, ...flags], phone.env);
  fails(push(), /could not put/);
  fails(push('--force'), /could not put/);
  const left = phone.files();
  assert.equal(Object.keys(left).length, 2);
  for (const [name, text] of Object.entries(left)) assert.match(`${name} ${text}`, /^\.push-\d+\.mp4\.old precious\n$/);
  const tokens = fs.readFileSync(at('stale/calls.log'), 'utf8').match(/\.push-[^.]+(?=\.mp4\.part)/g);
  assert.equal(new Set(tokens).size, 2);
  for (const token of tokens) assert.match(token, /^\.push-\d+-\d+-[0-9a-f]{16}$/);
});

test('push_videos.sh copies a folder, and refuses anything risky', () => {
  // A copy of the repository with a guitar-playalong folder next to it, which must never be read by default.
  for (const f of ['scripts/push_videos.sh', 'tools/playalong/adb_lib.sh']) {
    fs.mkdirSync(path.dirname(at('checkout', f)), { recursive: true });
    fs.copyFileSync(path.join(REPO, f), at('checkout', f));
  }
  fs.mkdirSync(at('guitar-playalong/output'), { recursive: true });
  fs.writeFileSync(at('guitar-playalong/output/Private.mp4'), 'private');
  const phone = fakePhone('bulk', { 'One.mp4': 'old' });
  const push = (args, env = {}) => sh('bash', [at('checkout/scripts/push_videos.sh'), ...args], { ...phone.env, FRETWISE_PLAYALONG_HOME: at('bulkhome'), ...env });

  fails(push([]), /Usage:[\s\S]*folder not found: .*bulkhome\/output/);
  fails(push([], { FRETWISE_PLAYALONG_HOME: '', HOME: at('bulkhome') }), /not found: .*\.local\/share\/fretwise-playalong\/output/);
  fs.mkdirSync(at('bulkhome/output'), { recursive: true });
  fails(push([]), /no \.mp4 files/);
  assert.ok(!fs.existsSync(at('bulk/calls.log')), 'the phone was never contacted');

  for (const f of ['One.mp4', "Two's (Play-Along).mp4"]) fs.writeFileSync(at('bulkhome/output', f), 'new');
  fs.writeFileSync(at('bulkhome/output/notes.txt'), 'not a video');
  fails(push([], { MOCK_DEVICES: 'OTHER\\tdevice\\nPIXEL\\tdevice\\n' }), /several devices/);
  fails(push([], { MOCK_DEVICES: 'PIXEL\\tunauthorized\\n' }), /unauthorized/);
  fails(push(['--serial', 'OTHER']), /not connected/);
  fails(push([], { MOCK_NO_APP: '1' }), /not installed/);
  fails(push(['--package', 'a;b']), /not a package name/);
  fails(push(['--bogus']), /unknown option/);
  for (const args of [[], ['--dry-run']]) fails(push(args), /One\.mp4 is already on the phone/);
  assert.match(ok(push(['--dry-run', '--force'])).out, /Dry run[\s\S]*Two's/);
  assert.deepEqual(phone.files(), { 'One.mp4': 'old' });

  ok(push(['--force', '--serial', 'PIXEL']));
  assert.deepEqual(phone.files(), { 'One.mp4': 'new', "Two's (Play-Along).mp4": 'new' });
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
