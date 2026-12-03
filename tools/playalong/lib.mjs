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
  for (const key of ['bpm', 'durationSec']) if (!isNumber(chart[key]) || chart[key] <= 0) errors.push(`${key} must be a positive number`);
  if (!isNumber(chart.bar1StartSec) || chart.bar1StartSec < 0) errors.push('bar1StartSec must be 0 or more');
  if (!Object.hasOwn(BEATS_PER_BAR, chart.timeSig)) errors.push(`timeSig must be one of ${Object.keys(BEATS_PER_BAR).join(', ')}`);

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
    previous = e;
  });
  if (events.length && !events.some(e => isText(e?.section))) warnings.push('no event has a section, so the app will show no section chips or looping');

  if (chart.beatPoints !== undefined) {
    if (!Array.isArray(chart.beatPoints)) errors.push('beatPoints must be a list');
    else chart.beatPoints.forEach((p, i, all) => {
      if (!isNumber(p?.t) || !isNumber(p?.b)) errors.push(`beatPoints[${i}] needs numbers t and b`);
      else if (i > 0 && !(p.t > all[i - 1]?.t && p.b > all[i - 1]?.b)) errors.push(`beatPoints[${i}]: t and b must both increase`);
    });
  }

  const custom = Object.keys(chart.customChords ?? {});
  const used = new Set(events.map(e => e?.c).filter(c => isText(c) && c !== 'N.C.'));
  for (const chord of used) {
    if (KNOWN_CHORDS.includes(chord)) continue;
    if (custom.includes(chord)) warnings.push(`${chord} comes from customChords: the video shows its diagram, but the app's Chord Practice doesn't`);
    else (strictChords ? errors : warnings).push(`${chord} isn't in Fretwise's chord library, so it gets no fretboard diagram`);
  }

  if (chart.capoLabel && !/^(no capo|capo \d+)$/i.test(chart.capoLabel)) warnings.push('capoLabel should be "No capo" or "Capo N"; the app reads the number from it');
  if (chart._draft !== undefined) draft.push('remove the "_draft" block once you have checked everything it lists');
  const labels = { title: chart.title, artist: chart.artist, keyLabel: chart.keyLabel, capoLabel: chart.capoLabel };
  events.forEach((e, i) => { labels[`events[${i}].section`] = e?.section; });
  for (const [key, value] of Object.entries(labels)) if (/\bTODO\b/.test(value ?? '')) draft.push(`${key} still says TODO`);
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
