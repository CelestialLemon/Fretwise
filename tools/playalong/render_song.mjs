#!/usr/bin/env node
// Renders a play-along video: the song's video (or a plain dark canvas for an audio file) with the chord highway on top.
import { spawn } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { parseArgs } from 'node:util';
import { HOME, UserError, ffmpeg, findChrome, probe, readChart, validateChart } from './lib.mjs';

const OVERLAY = path.join(path.dirname(fileURLToPath(import.meta.url)), 'overlay_3a.html');
const FPS = 24;
const CLIP_Y = 520; // The overlay only draws on the lower part of the frame.
const CLIP_H = 560;
const CANVAS = '#151210'; // The app's dark rosewood, behind audio-only songs.
const BYTES_PER_FRAME = 300_000;
const SIGNALS = ['SIGINT', 'SIGTERM'];

export const RENDER_OPTIONS = {
  media: { type: 'string' },
  'out-dir': { type: 'string' },
  'qa-dir': { type: 'string' },
  tmpdir: { type: 'string' },
  chrome: { type: 'string' },
  workers: { type: 'string', default: '4' },
  force: { type: 'boolean', default: false },
};

/** Talks to Chromium over the DevTools protocol. A request it doesn't answer within `timeoutMs` fails. */
class CDPClient {
  #id = 0;
  #pending = new Map();

  constructor(wsUrl, timeoutMs = 30_000) {
    this.timeoutMs = timeoutMs;
    this.ws = new WebSocket(wsUrl);
    this.ready = new Promise((resolve, reject) => {
      this.ws.addEventListener('open', resolve);
      this.ws.addEventListener('error', () => reject(new Error("Can't connect to Chromium")));
    });
    this.ws.addEventListener('message', ev => {
      const msg = JSON.parse(ev.data);
      const call = this.#pending.get(msg.id);
      if (!call) return;
      this.#pending.delete(msg.id);
      if (msg.error) call.reject(new Error(msg.error.message));
      else call.resolve(msg.result);
    });
    this.ws.addEventListener('close', () => {
      for (const { reject } of this.#pending.values()) reject(new UserError('Chromium quit before all frames were rendered'));
      this.#pending.clear();
    });
  }

  async send(method, params, sessionId) {
    await this.ready;
    if (this.ws.readyState !== WebSocket.OPEN) throw new UserError('Chromium quit before all frames were rendered');
    return new Promise((resolve, reject) => {
      const id = ++this.#id;
      const timer = setTimeout(() => {
        this.#pending.delete(id);
        reject(new UserError(`Chromium did not answer ${method} within ${this.timeoutMs / 1000}s`));
      }, this.timeoutMs);
      const settle = finish => value => { clearTimeout(timer); finish(value); };
      this.#pending.set(id, { resolve: settle(resolve), reject: settle(reject) });
      this.ws.send(JSON.stringify({ id, method, params, sessionId }));
    });
  }

  async evaluate(expression, sessionId) {
    const r = await this.send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true }, sessionId);
    if (r.exceptionDetails) throw new Error(`Overlay error: ${r.exceptionDetails.exception?.description ?? r.exceptionDetails.text}`);
    return r.result.value;
  }
}

async function launchChrome(bin, userDataDir) {
  // --no-sandbox: the only page it ever opens is our own overlay, and the sandbox is unavailable in containers.
  const proc = spawn(bin, [
    '--headless=new', '--remote-debugging-port=0', `--user-data-dir=${userDataDir}`, '--no-sandbox', '--disable-gpu',
    '--disable-dev-shm-usage', '--no-first-run', '--force-device-scale-factor=1', '--hide-scrollbars', 'about:blank',
  ], { stdio: ['ignore', 'ignore', 'pipe'] });
  let log = '';
  const wsUrl = await new Promise((resolve, reject) => {
    const fail = why => reject(new UserError(`Chromium (${bin}) ${why}:\n${log.trim().slice(-600)}`));
    const timer = setTimeout(() => { proc.kill('SIGKILL'); fail('did not start within 20s'); }, 20_000);
    proc.once('error', e => { clearTimeout(timer); fail(e.message); });
    proc.once('exit', () => { clearTimeout(timer); fail('exited at startup'); });
    proc.stderr.on('data', d => {
      log = (log + d).slice(-4000);
      const url = log.match(/DevTools listening on (ws:\S+)/)?.[1];
      if (url) { clearTimeout(timer); resolve(url); }
    });
  });
  return { proc, wsUrl };
}

async function stopChrome(proc) {
  const gone = proc.exitCode === null && proc.signalCode === null ? new Promise(r => proc.once('exit', r)) : null;
  proc.kill('SIGKILL');
  await gone; // Otherwise it may still be writing its profile while that's being deleted.
}

async function openOverlay(cdp, song) {
  const { targetId } = await cdp.send('Target.createTarget', { url: 'about:blank' });
  const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true });
  await cdp.send('Emulation.setDeviceMetricsOverride', { width: 1920, height: 1080, deviceScaleFactor: 1, mobile: false }, sessionId);
  await cdp.send('Emulation.setDefaultBackgroundColorOverride', { color: { r: 0, g: 0, b: 0, a: 0 } }, sessionId);
  await cdp.send('Page.navigate', { url: pathToFileURL(OVERLAY).href }, sessionId);
  for (let i = 0; !await cdp.evaluate('document.readyState === "complete" && typeof window.loadSong === "function"', sessionId); i++) {
    if (i === 100) throw new Error('The overlay page did not load');
    await new Promise(r => setTimeout(r, 100));
  }
  await cdp.evaluate('document.fonts.ready.then(() => true)', sessionId);
  // Parsed as JSON, because in a JavaScript literal a "__proto__" key would set fields that were never validated.
  await cdp.evaluate(`window.loadSong(JSON.parse(${JSON.stringify(JSON.stringify(song))}))`, sessionId);
  return sessionId;
}

/** Opens the overlay with `song` in its own Chromium, for the tests. `use` gets a function that evaluates JavaScript in it. */
export async function withOverlay(song, use, timeoutMs) {
  const profile = fs.mkdtempSync(path.join(os.tmpdir(), 'playalong-overlay-'));
  const { proc, wsUrl } = await launchChrome(findChrome(), profile);
  try {
    const cdp = new CDPClient(wsUrl, timeoutMs);
    const session = await openOverlay(cdp, song);
    return await use(expression => cdp.evaluate(expression, session));
  } finally {
    await stopChrome(proc);
    fs.rmSync(profile, { recursive: true, force: true, maxRetries: 5 });
  }
}

async function renderFrames({ song, chromeBin, workDir, framesDir, frameCount, workers }) {
  const { proc, wsUrl } = await launchChrome(chromeBin, path.join(workDir, 'chrome'));
  const killChrome = () => proc.kill('SIGKILL');
  // Ctrl-C: without Chromium the frames below fail, and the caller cleans up.
  for (const signal of SIGNALS) process.on(signal, killChrome);
  const t0 = Date.now();
  let next = 0;
  let done = 0;
  try {
    const cdp = new CDPClient(wsUrl);
    await Promise.all(Array.from({ length: workers }, async () => {
      const session = await openOverlay(cdp, song);
      for (let f = next++; f < frameCount; f = next++) {
        await cdp.evaluate(`window.renderAtTime(${(f / FPS).toFixed(6)})`, session);
        const { data } = await cdp.send('Page.captureScreenshot', {
          format: 'png', optimizeForSpeed: true, clip: { x: 0, y: CLIP_Y, width: 1920, height: CLIP_H, scale: 1 }, fromSurface: true,
        }, session);
        fs.writeFileSync(path.join(framesDir, `f_${String(f).padStart(5, '0')}.png`), Buffer.from(data, 'base64'));
        if (++done % 500 === 0 || done === frameCount) console.log(`  ${done}/${frameCount} frames (${((Date.now() - t0) / 1000).toFixed(0)}s)`);
      }
    }));
  } finally {
    await stopChrome(proc);
    for (const signal of SIGNALS) process.off(signal, killChrome);
  }
}

/** ffmpeg filter that turns the source video into the 1920x1080 background [bg]. */
function backgroundFilter(song, hasVideo) {
  const canvas = `color=c=${hasVideo ? '#140D09' : CANVAS}:s=1920x1080:r=${FPS}:d=${song.durationSec}`;
  const fill = 'scale=1920:1080:flags=lanczos:force_original_aspect_ratio=increase,crop=1920:1080';
  if (!hasVideo) return `${canvas}[bg];`;
  if (song.videoLayout === 'square') {
    return `[0:v]fps=${FPS},split=2[va][vb];[va]${fill},gblur=sigma=38,eq=brightness=-0.12:saturation=0.9[blur];` +
      `[vb]scale=610:610:flags=lanczos[art];[blur][art]overlay=(W-w)/2:42[bg];`;
  }
  // For videos whose own text sits low in the frame.
  if (song.videoLayout === 'full_noshift') return `[0:v]fps=${FPS},${fill}[bg];`;
  // Default: move the picture up so the chord highway covers less of it, and fill the gap with a blur.
  const shift = Math.round(Math.min(320, Math.max(0, Number(song.videoShiftY ?? 160))));
  return `${canvas}[base];[0:v]fps=${FPS},${fill},split=2[vmain][vfill];` +
    `[vfill]crop=1920:240:0:840,scale=1920:320,gblur=sigma=28[bgfill];[vmain]crop=1920:${1080 - shift}:0:${shift}[vtop];` +
    `[base][bgfill]overlay=0:760[b1];[b1][vtop]overlay=0:0[bg];`;
}

function composite({ song, media, hasVideo, framesDir, out }) {
  const fadeAt = Math.max(0, song.durationSec - 1.5).toFixed(2);
  ffmpeg([
    '-y',
    '-t', String(song.durationSec), '-i', media,
    '-framerate', String(FPS), '-i', path.join(framesDir, 'f_%05d.png'),
    '-filter_complex',
    `${backgroundFilter(song, hasVideo)}[bg][1:v]overlay=0:${CLIP_Y}:shortest=1,fade=t=out:st=${fadeAt}:d=1.5[outv];` +
      `[0:a:0]afade=t=out:st=${fadeAt}:d=1.5[outa]`,
    '-map', '[outv]', '-map', '[outa]',
    '-c:v', 'libx264', '-preset', 'fast', '-crf', '18', '-pix_fmt', 'yuv420p',
    '-c:a', 'aac', '-b:a', '192k', '-movflags', '+faststart',
    out,
  ]);
}

function findMedia(song, chartPath, media) {
  if (media) return path.resolve(media);
  if (!song.videoPath) throw new UserError('Pass the source video or audio with --media, or set videoPath in the chart.');
  // Relative to the chart, or to the folder above it (<workspace>/songs/x.json with <workspace>/raw/x.mp4).
  const dir = path.dirname(path.resolve(chartPath));
  return [path.resolve(dir, song.videoPath), path.resolve(dir, '..', song.videoPath)].find(f => fs.existsSync(f))
    ?? path.resolve(dir, song.videoPath);
}

/** Renders the chart and returns { video, stills }. */
/** Gives a finished video its final name. Without `force` it never replaces a file, not even one that appeared just now. */
export function publishVideo(tmpOut, out, force) {
  if (force) return fs.renameSync(tmpOut, out);
  try {
    try {
      fs.linkSync(tmpOut, out);
    } catch (e) {
      // Not every file system has hard links.
      if (!['EXDEV', 'EPERM', 'ENOTSUP', 'ENOSYS'].includes(e.code)) throw e;
      fs.copyFileSync(tmpOut, out, fs.constants.COPYFILE_EXCL);
    }
  } catch (e) {
    if (e.code !== 'EEXIST') throw e;
    throw new UserError(`${out} already exists. Pass --force to replace it.`);
  } finally {
    fs.rmSync(tmpOut, { force: true });
  }
}

/** Publishes a finished video and its QA stills under a per-output lock so concurrent renders cannot interleave. */
export function publishOutputs(tmpOut, out, stills, force) {
  const lockDir = path.join(path.dirname(out), `.${path.basename(out)}.publish.lock`);
  try {
    fs.mkdirSync(lockDir);
  } catch (e) {
    if (e.code === 'EEXIST') {
      throw new UserError(`Another render is publishing ${out}. If none is running, remove ${lockDir}`);
    }
    throw e;
  }
  try {
    publishVideo(tmpOut, out, force);
    try {
      for (const { tmp, file } of stills) fs.renameSync(tmp, file);
    } catch (e) {
      if (!force) fs.rmSync(out, { force: true }); // Safe: we still hold the publish lock.
      throw e;
    }
  } finally {
    fs.rmSync(lockDir, { recursive: true, force: true });
  }
}

export async function renderSong(chartPath, options) {
  const song = readChart(chartPath);
  const { errors } = validateChart(song);
  if (errors.length) throw new UserError(`${chartPath} is not a valid chart:\n- ${errors.join('\n- ')}`);
  const workers = Number(options.workers);
  if (!Number.isInteger(workers) || workers < 1 || workers > 16) throw new UserError('--workers must be between 1 and 16');

  const media = findMedia(song, chartPath, options.media);
  if (!fs.existsSync(media)) throw new UserError(`Source media not found: ${media}`);
  const outDir = path.resolve(options['out-dir'] ?? path.join(HOME, 'output'));
  const qaDir = path.resolve(options['qa-dir'] ?? path.join(outDir, 'qa', song.id));
  const out = path.join(outDir, song.outputFilename);
  if (out === media) throw new UserError('The output would replace the source media. Choose another --out-dir.');
  if (!options.force && fs.existsSync(out)) throw new UserError(`${out} already exists. Pass --force to replace it.`);
  const { hasVideo, hasAudio, durationSec } = probe(media);
  if (!hasAudio) throw new UserError(`${media} has no audio`);
  if (durationSec < song.durationSec - 1) {
    throw new UserError(`The source lasts ${durationSec.toFixed(1)}s, less than the chart's durationSec (${song.durationSec})`);
  }
  const chromeBin = findChrome(options.chrome);

  for (const dir of [outDir, qaDir]) {
    try {
      fs.mkdirSync(dir, { recursive: true });
      fs.accessSync(dir, fs.constants.W_OK);
    } catch (e) {
      throw new UserError(`Can't write to ${dir}: ${e.message}`);
    }
  }
  // Frames take 1-2 GB per song, so they go next to the output: /tmp is often a small RAM disk.
  const tmpRoot = path.resolve(options.tmpdir ?? (process.env.PLAYALONG_TMPDIR || outDir));
  fs.mkdirSync(tmpRoot, { recursive: true });
  const frameCount = Math.round(song.durationSec * FPS);
  const { bavail, bsize } = fs.statfsSync(tmpRoot);
  if (bavail * bsize < frameCount * BYTES_PER_FRAME) {
    console.warn(`warning: ${tmpRoot} may be too small for ${frameCount} frames; choose another folder with --tmpdir`);
  }

  const workDir = fs.mkdtempSync(path.join(tmpRoot, `.playalong-${song.id}-`));
  const runTag = `${process.pid}-${crypto.randomBytes(4).toString('hex')}`;
  const tmpOut = out.replace(/\.mp4$/, `.${runTag}.tmp.mp4`);
  const stills = [['early', 0.16], ['mid', 0.5], ['late', 0.82]].map(([tag, at]) => ({
    at: (song.durationSec * at).toFixed(1),
    file: path.join(qaDir, `${song.id}_${tag}.jpg`),
    tmp: path.join(qaDir, `${song.id}_${tag}.${runTag}.tmp.jpg`),
  }));
  const cleanUp = () => {
    fs.rmSync(workDir, { recursive: true, force: true, maxRetries: 5 });
    for (const f of [tmpOut, ...stills.map(s => s.tmp)]) fs.rmSync(f, { force: true });
  };
  // Keep Node alive when interrupted, so that the running step fails and `finally` deletes the frames.
  const stayAlive = () => console.error('Interrupted, cleaning up...');
  for (const signal of SIGNALS) process.on(signal, stayAlive);
  try {
    const framesDir = path.join(workDir, 'frames');
    fs.mkdirSync(framesDir);
    console.log(`Rendering "${song.title}" (${song.durationSec}s, ${frameCount} frames) over ${hasVideo ? 'its video' : 'a plain canvas (audio-only source)'}`);
    await renderFrames({ song, chromeBin, workDir, framesDir, frameCount, workers });
    console.log('Encoding the video...');
    composite({ song, media, hasVideo, framesDir, out: tmpOut });
    const made = probe(tmpOut);
    if (!made.hasVideo || !made.hasAudio || Math.abs(made.durationSec - song.durationSec) > 1.5) {
      throw new UserError(`The encoded video is incomplete (${made.durationSec.toFixed(1)}s of ${song.durationSec}s)`);
    }
    for (const { at, tmp } of stills) ffmpeg(['-y', '-ss', at, '-i', tmpOut, '-frames:v', '1', '-update', '1', tmp]);
    publishOutputs(tmpOut, out, stills, options.force);
  } finally {
    cleanUp();
    for (const signal of SIGNALS) process.off(signal, stayAlive);
  }

  return { video: out, stills: stills.map(s => s.file) };
}

/** Runs an async main function, printing expected problems without a stack trace. */
export async function runMain(main) {
  try {
    await main();
  } catch (e) {
    const expected = e instanceof UserError || e.code?.startsWith?.('ERR_PARSE_ARGS');
    console.error(expected ? `error: ${e.message}` : e);
    process.exitCode = 1;
  }
}

export async function renderCommand(args) {
  const { values, positionals } = parseArgs({ args, options: RENDER_OPTIONS, allowPositionals: true });
  if (positionals.length !== 1) throw new UserError('Usage: render <chart.json> [--media <file>] [--out-dir <dir>] [--qa-dir <dir>] [--tmpdir <dir>] [--chrome <path>] [--workers N] [--force]');
  const { video, stills } = await renderSong(positionals[0], values);
  console.log(`Video: ${video}\nLook at these before using it:\n${stills.map(s => `  ${s}`).join('\n')}`);
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  runMain(() => renderCommand(process.argv.slice(2)));
}
