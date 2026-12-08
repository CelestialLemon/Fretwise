// Chart validation and export, plus the media helpers shared by playalong.mjs and render_song.mjs.
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

/** Where song workspaces and rendered videos live. Outside git, because they hold copyrighted media. */
export const HOME = process.env.FRETWISE_PLAYALONG_HOME || path.join(os.homedir(), '.local/share/fretwise-playalong');

/** Shapes with a fretboard diagram in the app's ChordLibrary.kt and in overlay_3a.html. The tests keep all three in sync. */
export const KNOWN_CHORDS = [
  'C', 'G', 'D', 'Em', 'Am', 'Am7', 'Dm', 'A', 'E', 'F', 'Fmaj7', 'Bm', 'Bm7', 'B7', 'B', 'D/F#',
  'Dsus4', 'Asus2', 'Asus4', 'Cadd9', 'Em7', 'F#m', 'C#m', 'G#m',
];
export const BEATS_PER_BAR = { '2/4': 2, '3/4': 3, '4/4': 4, '6/8': 6 };

/** An expected problem: the CLI prints its message without a stack trace. */
export class UserError extends Error {}

export function readChart(file) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch (e) {
    throw new UserError(`Can't read chart ${file}: ${e.message}`);
  }
}

const isNumber = v => typeof v === 'number' && Number.isFinite(v);
const isText = v => typeof v === 'string' && v.trim() !== '';

const isList = (v, length) => Array.isArray(v) && (length === undefined || v.length === length);
const isRecord = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const isWhole = (v, min, max) => Number.isInteger(v) && v >= min && v <= max;
/** A short label that can't hold markup. */
const isToken = (v, pattern) => (typeof v === 'string' || typeof v === 'number') && pattern.test(v);

/** What's wrong with a customChords entry, or null. */
function chordShapeProblem(shape) {
  if (!isRecord(shape)) return 'must be an object';
  const { frets, fingers, baseFret, barre } = shape;
  if (!isList(frets, 6) || !frets.every(f => f === null || f === 'x' || isWhole(f, -1, 24))) return 'frets must be a list of 6: 0 to 24, -1, "x" or null';
  if (fingers != null && !(isList(fingers, 6) && fingers.every(f => f === null || isToken(f, /^[0-4T]?$/i)))) {
    return 'fingers must be a list of 6: 0 to 4, "T" or null';
  }
  if (baseFret !== undefined && !isWhole(baseFret, 1, 24)) return 'baseFret must be 1 to 24';
  if (barre != null && !(isRecord(barre) && isWhole(barre.fret, 1, 24) && isWhole(barre.from, 0, 5) && isWhole(barre.to, barre.from, 5))) {
    return 'barre needs fret (1 to 24), and from and to (strings 0 to 5)';
  }
  return null;
}

/** What's wrong with a strumPatterns entry, or null. */
function strumPatternProblem(pattern) {
  if (!isRecord(pattern)) return 'must be an object';
  if (!isNumber(pattern.cycleBeats) || pattern.cycleBeats <= 0) return 'cycleBeats must be more than 0';
  const { slots } = pattern;
  if (!isList(slots) || !isWhole(slots.length, 1, 32)) return 'slots must be a list of 1 to 32';
  if (!slots.every(s => ['down', 'up', 'dot'].includes(s?.dir) && isToken(s.lbl ?? '', /^[\w&+. -]{0,6}$/))) {
    return 'each slot needs dir ("down", "up" or "dot") and a short lbl';
  }
  return null;
}

// "TODO", "[TODO]", "TODO: ...", "TODO (...)", "TODO - ..." and "Capo TODO", but not "TODO DE TI" or "Sobre Todo (Live)":
// it's also a word in Spanish song titles. The app applies the same rule when it imports a chart (ChartRepository.kt).
/** The longest chord loop the app's chord changes take (MaxChordChanges in ChordChanges.kt). */
const MAX_LOOP = 16;

const isTodo = v => typeof v === 'string' && (/^\s*\[?todo(\s*([:(\[\]]|$)|\s+-|-\s)/i.test(v) || /\p{Ll}\s+TODO\s*$/u.test(v));

/** Returns { errors, warnings, draft } for a parsed chart. `draft` lists what still needs a human check. */
export function validateChart(chart, { strictChords = false } = {}) {
  const errors = [];
  const warnings = [];
  const draft = [];
  if (chart === null || typeof chart !== 'object' || Array.isArray(chart)) {
    return { errors: ['the file must hold one JSON object'], warnings, draft };
  }

  if (typeof chart.id !== 'string' || !/^[a-z0-9_]+$/.test(chart.id)) errors.push('id must use only a-z, 0-9 and _');
  for (const key of ['title', 'artist']) if (!isText(chart[key])) errors.push(`${key} is missing`);
  for (const key of ['keyLabel', 'capoLabel']) if (typeof chart[key] !== 'string') errors.push(`${key} must be text`);
  for (const key of ['bpm', 'durationSec']) if (!isNumber(chart[key]) || chart[key] <= 0) errors.push(`${key} must be a positive number`);
  if (!isNumber(chart.bar1StartSec) || chart.bar1StartSec < 0) errors.push('bar1StartSec must be 0 or more');
  if (typeof chart.timeSig !== 'string' || !Object.hasOwn(BEATS_PER_BAR, chart.timeSig)) errors.push(`timeSig must be one of ${Object.keys(BEATS_PER_BAR).join(', ')}`);

  const file = chart.outputFilename;
  // The last group is refused by Android's shared storage; the first two would escape the target folder.
  if (!isText(file) || !/^[^/\\:*?"<>|\x00-\x1f]+\.mp4$/.test(file) || file.includes('..') || /^[-. ]/.test(file)) {
    errors.push('outputFilename must be a plain .mp4 filename (no folders, "..", or any of :*?"<>|)');
  }

  const events = Array.isArray(chart.events) ? chart.events : [];
  if (!events.length) errors.push('events is empty');
  let previous = null;
  events.forEach((e, i) => {
    const at = `events[${i}]`;
    if (!isText(e?.c)) errors.push(`${at}.c must be a chord name or "N.C."`);
    if (!isNumber(e?.b) || e.b < 0) errors.push(`${at}.b must be 0 or more`);
    if (!isNumber(e?.n) || e.n <= 0) errors.push(`${at}.n must be more than 0`);
    if (previous && e?.b <= previous.b) errors.push(`${at}.b must be later than the event before it`);
    else if (previous && e?.b < previous.b + previous.n - 1e-6) warnings.push(`${at} starts before the event before it ends`);
    // Kotlin refuses the whole chart if one of these has the wrong type. Only section and strum can be null (SongChart.kt).
    for (const key of ['section', 'strum']) if (e?.[key] != null && typeof e[key] !== 'string') errors.push(`${at}.${key} must be text`);
    if (e?.letRing !== undefined && typeof e.letRing !== 'boolean') errors.push(`${at}.letRing must be true or false`);
    previous = e;
  });
  if (events.length && !events.some(e => isText(e?.section))) warnings.push('no event has a section, so the app will show no section chips or looping');

  // Practice loops for the app's chord changes: a few chord orders worth drilling, e.g. the chorus or a hard change.
  // The app refuses the whole chart if one is broken (ChartRepository.kt), with the same limits.
  if (chart.loops !== undefined) {
    const inSong = new Set(events.map(e => e?.c));
    if (!Array.isArray(chart.loops)) errors.push('loops must be a list');
    else chart.loops.forEach((loop, i) => {
      const at = `loops[${i}]`;
      if (loop?.name !== undefined && typeof loop.name !== 'string') errors.push(`${at}.name must be text`);
      const chords = loop?.chords;
      if (!Array.isArray(chords) || chords.length < 2 || chords.length > MAX_LOOP) errors.push(`${at}.chords must list 2 to ${MAX_LOOP} chords`);
      else if (!chords.every(isText)) errors.push(`${at}.chords must be chord names`);
      else if (new Set(chords).size < 2) errors.push(`${at} needs at least two different chords`);
      else for (const c of chords) if (c === 'N.C.' || !inSong.has(c)) errors.push(`${at}: ${c} isn't a chord in events`);
    });
  } else if (events.length) {
    warnings.push('no loops, so the app offers no ready-made chord changes for this song');
  }

  if (chart.beatPoints !== undefined) {
    if (!Array.isArray(chart.beatPoints)) errors.push('beatPoints must be a list');
    else chart.beatPoints.forEach((p, i, all) => {
      if (!isNumber(p?.t) || !isNumber(p?.b)) errors.push(`beatPoints[${i}] needs numbers t and b`);
      else if (i > 0 && !(p.t > all[i - 1]?.t && p.b > all[i - 1]?.b)) errors.push(`beatPoints[${i}]: t and b must both increase`);
    });
  }

  if (chart.beatsPerDot !== undefined && !(isNumber(chart.beatsPerDot) && chart.beatsPerDot >= 0.25 && chart.beatsPerDot <= 16)) {
    errors.push('beatsPerDot must be 0.25 to 16');
  }
  for (const [key, problemWith] of [['customChords', chordShapeProblem], ['strumPatterns', strumPatternProblem]]) {
    if (chart[key] === undefined) continue;
    if (!isRecord(chart[key])) errors.push(`${key} must be an object`);
    else for (const [name, entry] of Object.entries(chart[key])) {
      const problem = problemWith(entry);
      if (problem) errors.push(`${key}["${name}"]: ${problem}`);
    }
  }

  const custom = isRecord(chart.customChords) ? Object.keys(chart.customChords) : [];
  const used = new Set(events.map(e => e?.c).filter(c => isText(c) && c !== 'N.C.'));
  for (const chord of used) {
    if (KNOWN_CHORDS.includes(chord)) continue;
    if (custom.includes(chord)) warnings.push(`${chord} comes from customChords: the video shows its diagram, but the app's Chord Practice doesn't`);
    else (strictChords ? errors : warnings).push(`${chord} isn't in Fretwise's chord library, so it gets no fretboard diagram`);
  }

  if (isText(chart.capoLabel) && !/^(no capo|capo \d+)$/i.test(chart.capoLabel)) warnings.push('capoLabel should be "No capo" or "Capo N"; the app reads the number from it');
  if (chart._draft !== undefined) draft.push('remove the "_draft" block once you have checked everything it lists');
  const labels = { title: chart.title, artist: chart.artist, keyLabel: chart.keyLabel, capoLabel: chart.capoLabel };
  events.forEach((e, i) => { for (const key of ['c', 'section']) labels[`events[${i}].${key}`] = e?.[key]; });
  for (const [key, value] of Object.entries(labels)) if (isTodo(value)) draft.push(`${key} still says TODO`);
  return { errors, warnings, draft };
}

/** Checks that the rendered video belongs to the chart. Returns a list of errors. */
export function validateMedia(chart, file) {
  if (!fs.existsSync(file)) return [`video not found: ${file}`];
  const errors = [];
  if (path.basename(file) !== chart.outputFilename) errors.push(`the video is named "${path.basename(file)}" but outputFilename is "${chart.outputFilename}"`);
  const media = probe(file);
  if (!media.hasVideo) errors.push('the file has no video stream');
  if (!media.hasAudio) errors.push('the file has no audio stream');
  if (Math.abs(media.durationSec - chart.durationSec) > 3) {
    errors.push(`the video lasts ${media.durationSec.toFixed(1)}s but durationSec is ${chart.durationSec}`);
  }
  return errors;
}

const pick = (source, keys) => Object.fromEntries(keys.filter(k => source[k] !== undefined).map(k => [k, source[k]]));

/** The chart as the app needs it. An allowlist, so lyrics and local file paths can't slip through. */
export function exportChart(chart) {
  const out = pick(chart, ['id', 'title', 'artist', 'keyLabel', 'capoLabel', 'bpm', 'bar1StartSec', 'timeSig', 'durationSec', 'outputFilename']);
  out.events = chart.events.map(e => pick(e, ['c', 'b', 'n', 'section', 'strum', 'letRing']));
  if (chart.beatPoints?.length) out.beatPoints = chart.beatPoints.map(p => pick(p, ['t', 'b']));
  if (chart.loops?.length) out.loops = chart.loops.map(l => pick(l, ['name', 'chords']));
  return out;
}

/** Runs a command to completion and returns its stdout. Any failure throws, with the end of stderr. */
export function run(cmd, args, options = {}) {
  const r = spawnSync(cmd, args, { encoding: 'utf8', maxBuffer: 256 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe'], ...options });
  if (r.error) throw new UserError(r.error.code === 'ENOENT' ? `${cmd} not found. Run "playalong.mjs doctor".` : `${cmd} failed: ${r.error.message}`);
  if (r.status !== 0) {
    throw new UserError(`${path.basename(cmd)} failed (${r.signal ?? `exit code ${r.status}`}):\n${(r.stderr ?? '').trim().split('\n').slice(-15).join('\n')}`);
  }
  return r.stdout;
}

export const ffmpeg = args => run('ffmpeg', ['-hide_banner', '-nostdin', '-loglevel', 'error', ...args]);

export function probe(file) {
  const info = JSON.parse(run('ffprobe', ['-v', 'error', '-show_streams', '-show_format', '-of', 'json', path.resolve(file)]));
  const streams = info.streams ?? [];
  return {
    durationSec: Number(info.format?.duration ?? 0),
    hasAudio: streams.some(s => s.codec_type === 'audio'),
    // Cover art in an audio file is also listed as a video stream.
    hasVideo: streams.some(s => s.codec_type === 'video' && !s.disposition?.attached_pic),
  };
}

const isExecutable = file => {
  try {
    fs.accessSync(file, fs.constants.X_OK);
    return fs.statSync(file).isFile();
  } catch {
    return false;
  }
};

export const onPath = names => (process.env.PATH ?? '').split(path.delimiter).filter(Boolean)
  .flatMap(dir => names.map(n => path.join(dir, n))).find(isExecutable);

/** Finds a Chromium binary, or throws with how to get one. */
export function findChrome(explicit) {
  const chosen = explicit || process.env.PLAYALONG_CHROME || process.env.CHROME_PATH;
  if (chosen) {
    if (isExecutable(chosen)) return chosen;
    throw new UserError(`Chromium not found at ${chosen}`);
  }
  const cache = process.env.PLAYWRIGHT_BROWSERS_PATH || path.join(os.homedir(), '.cache/ms-playwright');
  const builds = (fs.existsSync(cache) ? fs.readdirSync(cache) : [])
    .filter(d => /^chromium-\d+$/.test(d))
    .sort((a, b) => b.split('-')[1] - a.split('-')[1]);
  for (const build of builds) {
    for (const dir of fs.readdirSync(path.join(cache, build)).filter(d => d.startsWith('chrome-linux'))) {
      const bin = path.join(cache, build, dir, 'chrome');
      if (isExecutable(bin)) return bin;
    }
  }
  const found = onPath(['chromium', 'chromium-browser', 'google-chrome', 'google-chrome-stable']);
  if (found) return found;
  throw new UserError('No Chromium found. Run "npx playwright install chromium", or point --chrome or PLAYALONG_CHROME at a Chrome or Chromium binary.');
}
