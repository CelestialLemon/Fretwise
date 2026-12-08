#!/usr/bin/env node
// Turns a song into a Fretwise play-along. README.md in this folder is the full walkthrough.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import {
  BEATS_PER_BAR, HOME, SONG_FILE_EXTENSION, UserError, exportChart, ffmpeg, findChrome, onPath, probe, readChart, run, validateChart,
  validateMedia, writeSongFile,
} from './lib.mjs';
import { renderCommand, runMain } from './render_song.mjs';

const TOOLS = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(TOOLS, '../..');
const PYTHON = process.env.PLAYALONG_PYTHON || 'python3';

const USAGE = `Usage: playalong.mjs <command>

  doctor                         Check that everything needed is installed
  analyze <media> --workdir <dir> [--capo N] [--bpm N] [--phase S] [--time-sig 4/4]
                                 [--id x] [--title "..."] [--artist "..."] [--force]
                                 Estimate tempo, key and chords, and write chart.draft.json to correct by ear
  validate <chart.json> [--media <video.mp4>] [--strict-chords]
                                 Check a chart, and that a rendered video belongs to it
  render <chart.json> [--media <file>] [--out-dir <dir>] [--qa-dir <dir>] [--tmpdir <dir>]
                                 [--chrome <path>] [--workers N] [--force]
                                 Render the play-along video from the song's video or audio
  export-chart <chart.json> --out <app-chart.json> [--force]
                                 Write the chart the app needs, without lyrics or local paths
  pack <chart.json> [--video <video.mp4>] --out <song.fretwise> [--force]
                                 Make a song file: the chart and video in one file, to share or import
                                 in the app (Add song → Import a song file)
  push <chart.json> <video.mp4> [--serial <id>] [--dry-run] [--force] [--package <name>]
                                 Copy the pair to a phone over adb

Workspaces and videos belong outside git, in ${HOME} (set FRETWISE_PLAYALONG_HOME to change it).`;

/** Parses args and checks how many positionals there are. */
function parse(args, names, options = {}) {
  const { values, positionals } = parseArgs({ args, options, allowPositionals: true });
  if (positionals.length !== names.length) throw new UserError(`Expected: ${names.map(n => `<${n}>`).join(' ') || 'no arguments'}`);
  return { values, positionals };
}

/** Reads a chart that's about to reach the app. Stops if it's invalid, or still an unreviewed draft. */
function readFinishedChart(file) {
  const chart = readChart(file);
  const { errors, warnings, draft } = validateChart(chart);
  warnings.forEach(w => console.warn(`warning: ${w}`));
  const problems = [...errors, ...draft];
  if (problems.length) throw new UserError(`${file} isn't ready:\n- ${problems.join('\n- ')}`);
  return chart;
}

function doctor(args) {
  parse(args, []);
  let missing = 0;
  const check = (name, test, fix, optional = false) => {
    let detail;
    let ok = true;
    try { detail = test(); } catch (e) { ok = false; detail = e.message.split('\n')[0]; }
    if (!ok && !optional) missing++;
    console.log(`${ok ? 'ok      ' : optional ? 'optional' : 'MISSING '}  ${name}${detail ? `: ${detail}` : ''}`);
    if (!ok) console.log(`          ${fix.join('\n          ')}`);
  };
  const ffmpegFix = ['brew install ffmpeg'];
  check('Node 22+', () => {
    if (Number(process.versions.node.split('.')[0]) < 22) throw new Error(`found ${process.version}`);
    return process.version;
  }, ['brew install node']);
  check(`Python with numpy and scipy (${PYTHON})`, () => run(PYTHON, ['-c', 'import sys, numpy, scipy; print(sys.version.split()[0], "numpy", numpy.__version__, "scipy", scipy.__version__)']).trim(), [
    `python3 -m venv ${HOME}/venv`,
    `${HOME}/venv/bin/pip install numpy scipy`,
    `export PLAYALONG_PYTHON=${HOME}/venv/bin/python`,
  ]);
  check('ffmpeg with libx264 and aac', () => {
    const encoders = run('ffmpeg', ['-hide_banner', '-encoders']);
    for (const e of ['libx264', 'aac']) if (!new RegExp(`\\s${e}\\s`).test(encoders)) throw new Error(`no ${e} encoder`);
  }, ffmpegFix);
  check('ffprobe', () => { run('ffprobe', ['-version']); }, ffmpegFix);
  check('Chromium', () => {
    const bin = findChrome();
    return `${run(bin, ['--version']).trim()} (${bin})`;
  }, ['npx playwright install chromium', 'or: export PLAYALONG_CHROME=/path/to/chrome']);
  check('Fonts Fraunces and Instrument Sans (other fonts are used without them)', () => {
    const fonts = run('fc-list', [':', 'family']);
    for (const f of ['Fraunces', 'Instrument Sans']) if (!fonts.includes(f)) throw new Error(`${f} not installed`);
  }, ['Download both from fonts.google.com into ~/.local/share/fonts, then run: fc-cache -f'], true);
  check('adb (only to copy songs over USB)', () => {
    const sdk = process.env.ANDROID_HOME || path.join(os.homedir(), 'Android/Sdk');
    const bin = process.env.ADB || onPath(['adb']) || path.join(sdk, 'platform-tools/adb');
    return `${run(bin, ['--version']).split('\n')[0]} (${bin})`;
  }, [
    'curl -LO https://dl.google.com/android/repository/platform-tools-latest-linux.zip',
    'unzip platform-tools-latest-linux.zip -d ~/Android/Sdk',
  ], true);
  console.log(missing ? `\n${missing} required tool(s) missing.` : '\nReady.');
  if (missing) process.exitCode = 1;
}

/** Turns the bar-by-bar guesses into chart events: one per bar, or two where the halves differ. */
function draftEvents(bars, perBar) {
  return bars.flatMap(({ bar, halves: [a, b] }) => {
    const start = (bar - 1) * perBar;
    return a.shape === b.shape
      ? [{ c: a.shape, b: start, n: perBar }]
      : [{ c: a.shape, b: start, n: perBar / 2 }, { c: b.shape, b: start + perBar / 2, n: perBar / 2 }];
  });
}

function analyze(args) {
  const { values, positionals: [media] } = parse(args, ['media'], {
    workdir: { type: 'string' }, capo: { type: 'string', default: '0' }, bpm: { type: 'string' }, phase: { type: 'string' },
    'time-sig': { type: 'string', default: '4/4' }, id: { type: 'string' }, title: { type: 'string' }, artist: { type: 'string' },
    force: { type: 'boolean', default: false },
  });
  if (!values.workdir) throw new UserError(`--workdir is required, e.g. --workdir ${HOME}/my_song`);
  if (!fs.existsSync(media)) throw new UserError(`Not found: ${media}`);
  const perBar = BEATS_PER_BAR[values['time-sig']];
  if (!perBar) throw new UserError(`--time-sig must be one of ${Object.keys(BEATS_PER_BAR).join(', ')}`);
  if (!probe(media).hasAudio) throw new UserError(`${media} has no audio`);
  const draftFile = path.resolve(values.workdir, 'chart.draft.json');
  if (fs.existsSync(draftFile) && !values.force) throw new UserError(`${draftFile} already exists. Pass --force to replace it.`);

  const dsp = path.resolve(values.workdir, 'dsp');
  fs.mkdirSync(dsp, { recursive: true });
  const wav = path.join(dsp, 'audio.wav');
  ffmpeg(['-y', '-i', path.resolve(media), '-map', '0:a:0', '-ac', '1', '-ar', '44100', '-c:a', 'pcm_s16le', wav]);
  const python = (script, name, extra) => {
    const json = run(PYTHON, [path.join(TOOLS, script), ...extra, '--json', '--report', path.join(dsp, `${name}.txt`)]);
    fs.writeFileSync(path.join(dsp, `${name}.json`), json);
    return JSON.parse(json);
  };
  const song = python('dsp_analyze.py', 'analysis', [wav]);
  const bpm = Number(values.bpm ?? song.bpm);
  // The estimated phase is some beat within the first one; step forward to where the music starts.
  const beat = 60 / bpm;
  const phase = Number(values.phase ?? (song.phaseSec + Math.max(0, Math.ceil((song.audibleStartSec - song.phaseSec) / beat - 0.25)) * beat).toFixed(4));
  const capo = Number(values.capo);
  const audit = python('dsp_bar_audit.py', 'bars', [
    '--wav', wav, '--bpm', String(bpm), '--phase', String(phase), '--time-sig', values['time-sig'], '--capo', String(capo),
  ]);

  const title = values.title ?? path.parse(media).name;
  const id = values.id ?? (title.toLowerCase().normalize('NFKD').replace(/\p{M}/gu, '').replace(/[^a-z0-9]+/g, '_').replace(/^_+|_+$/g, '') || 'song');
  const events = draftEvents(audit.bars, perBar);
  if (events.length) events[0].section = 'TODO: name the sections';
  const draft = {
    _draft: {
      status: 'DRAFT. Every value below is a guess by software. Correct it by ear, then delete this _draft block.',
      mustVerify: [
        `bpm ${bpm}${values.bpm ? ' (given)' : ': could be half or double the real tempo. For 6/8, bpm counts eighth notes.'}`,
        `bar1StartSec ${phase}${values.phase ? ' (given)' : ': this is a beat, but not necessarily beat 1 of a bar. See the first beats in dsp/bars.txt.'}`,
        `key: best guesses are ${song.keyEarly.map(k => k.key).join(', ') || 'unclear'}${song.keyLate[0]?.key !== song.keyEarly[0]?.key ? `; the end sounds like ${song.keyLate[0]?.key}, so check for a key change` : ''}`,
        'capo: choose one that gives easy shapes. The events hold the shapes to play with it, not the sounding chords.',
        'every chord and how long it lasts: these are rough major/minor guesses',
        'sections (Verse, Chorus...) and strumming, which are not detected at all',
        'durationSec, title, artist and outputFilename',
      ],
    },
    id,
    title,
    artist: values.artist ?? 'TODO',
    keyLabel: `TODO (maybe ${song.keyEarly[0]?.key ?? 'unclear'})`,
    capoLabel: capo ? `Capo ${capo}` : 'No capo',
    bpm,
    bar1StartSec: phase,
    timeSig: values['time-sig'],
    durationSec: Math.floor(song.durationSec * 10) / 10,
    outputFilename: `${title.replace(/[/\\:*?"<>|\x00-\x1f]|\.\.+/g, '').replace(/^[-. ]+/, '') || id} (Play-Along).mp4`,
    videoPath: path.resolve(media),
    events,
  };
  fs.writeFileSync(draftFile, `${JSON.stringify(draft, null, 2)}\n`);
  console.log(fs.readFileSync(path.join(dsp, 'analysis.txt'), 'utf8'));
  console.log(`Bar-by-bar chord guesses: ${path.join(dsp, 'bars.txt')}\nDraft chart: ${draftFile}\n\nThe draft is NOT a transcription. Before using it, check by ear:`);
  draft._draft.mustVerify.forEach(v => console.log(`- ${v}`));
}

function validate(args) {
  const { values, positionals: [file] } = parse(args, ['chart.json'], { media: { type: 'string' }, 'strict-chords': { type: 'boolean', default: false } });
  const chart = readChart(file);
  const { errors, warnings, draft } = validateChart(chart, { strictChords: values['strict-chords'] });
  if (values.media && !errors.length) errors.push(...validateMedia(chart, values.media));
  errors.forEach(e => console.error(`error: ${e}`));
  warnings.forEach(w => console.warn(`warning: ${w}`));
  draft.forEach(d => console.warn(`draft: ${d}`));
  if (errors.length) process.exitCode = 1;
  else console.log(draft.length ? `${file} is valid, but still a draft` : `${file} is valid`);
}

function exportCommand(args) {
  const { values, positionals: [file] } = parse(args, ['chart.json'], { out: { type: 'string' }, force: { type: 'boolean', default: false } });
  if (!values.out) throw new UserError('--out is required');
  const chart = readFinishedChart(file);
  if (path.resolve(values.out) === path.resolve(file)) throw new UserError('--out would replace the source chart');
  if (fs.existsSync(values.out) && !values.force) throw new UserError(`${values.out} already exists. Pass --force to replace it.`);
  fs.mkdirSync(path.dirname(path.resolve(values.out)), { recursive: true });
  fs.writeFileSync(values.out, `${JSON.stringify(exportChart(chart), null, 2)}\n`);
  console.log(`Wrote ${values.out}`);
}

function pack(args) {
  const { values, positionals: [file] } = parse(args, ['chart.json'], {
    video: { type: 'string' }, out: { type: 'string' }, force: { type: 'boolean', default: false },
  });
  if (!values.out) throw new UserError('--out is required');
  if (!values.out.toLowerCase().endsWith(SONG_FILE_EXTENSION)) throw new UserError(`--out must end in ${SONG_FILE_EXTENSION}, so the app knows it`);
  const chart = readFinishedChart(file);
  if (fs.existsSync(path.join(REPO, 'app/src/main/assets/charts', `${chart.id}.json`))) {
    throw new UserError(`"${chart.id}" is built into the app, which would reject this song. Choose another id.`);
  }
  if (values.video) {
    const errors = validateMedia(chart, values.video);
    if (errors.length) throw new UserError(`The chart and video don't match:\n- ${errors.join('\n- ')}`);
  }
  if (fs.existsSync(values.out) && !values.force) throw new UserError(`${values.out} already exists. Pass --force to replace it.`);
  fs.mkdirSync(path.dirname(path.resolve(values.out)), { recursive: true });
  writeSongFile(chart, values.video, values.out);
  console.log(`Wrote ${values.out}${values.video ? '' : ', without a video'}`);
}

function push(args) {
  const { values, positionals: [file, video] } = parse(args, ['chart.json', 'video.mp4'], {
    serial: { type: 'string' }, package: { type: 'string' },
    'dry-run': { type: 'boolean', default: false }, force: { type: 'boolean', default: false },
  });
  const chart = readFinishedChart(file);
  if (fs.existsSync(path.join(REPO, 'app/src/main/assets/charts', `${chart.id}.json`))) {
    throw new UserError(`"${chart.id}" is built into the app, which would reject this chart. Choose another id.`);
  }
  const errors = validateMedia(chart, video);
  if (errors.length) throw new UserError(`The chart and video don't match:\n- ${errors.join('\n- ')}`);

  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'playalong-push-'));
  try {
    const appChart = path.join(tmp, `${chart.id}.json`);
    fs.writeFileSync(appChart, JSON.stringify(exportChart(chart), null, 2));
    const flags = [
      ...(values.serial ? ['--serial', values.serial] : []), ...(values.package ? ['--package', values.package] : []),
      ...(values['dry-run'] ? ['--dry-run'] : []), ...(values.force ? ['--force'] : []),
    ];
    const r = spawnSync('bash', [path.join(TOOLS, 'push_song.sh'), '--chart', appChart, '--video', path.resolve(video), ...flags], { stdio: 'inherit' });
    process.exitCode = r.status ?? 1;
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
}

const COMMANDS = { doctor, analyze, validate, render: renderCommand, 'export-chart': exportCommand, pack, push };
const [command, ...rest] = process.argv.slice(2);
runMain(async () => {
  if (!command || ['help', '--help', '-h'].includes(command) || rest.includes('--help')) return console.log(USAGE);
  if (!Object.hasOwn(COMMANDS, command)) throw new UserError(`Unknown command "${command}"\n\n${USAGE}`);
  await COMMANDS[command](rest);
});
