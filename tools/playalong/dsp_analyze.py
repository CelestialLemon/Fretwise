#!/usr/bin/env python3
"""Estimates tempo, beat phase and key of a WAV file, as a starting point for charting a song by ear."""
import argparse

import numpy as np
from scipy import signal

from dsp_common import NOTE_NAMES, chroma, emit, load_mono

NOTE = ("Estimates only. Tempo can be half or double the real one, `phase` is a beat but not necessarily beat 1 of a "
        "bar, and the key is often confused with its relative major/minor. Check all of them by ear.")
KEY_MAJOR = np.array([6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88])
KEY_MINOR = np.array([6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17])


def onset_envelopes(sr, x, bands, hop=512):
    """Spectral flux per frequency band: peaks where notes or drums start."""
    f, t, z = signal.stft(x, fs=sr, nperseg=2048, noverlap=2048 - hop)
    mag = np.abs(z).astype(np.float32)
    del z
    return t[1:], [
        np.mean(np.maximum(0, np.diff(np.log1p(10.0 * mag[(f >= lo) & (f <= hi)]), axis=1)), axis=0)
        for lo, hi in bands
    ]


def beat_phase(t, env, period, bins):
    """Folds the envelope over one beat. Returns (how peaked it is, where the peak is in seconds)."""
    idx = np.minimum(((t % period) / period * bins).astype(int), bins - 1)
    h = np.bincount(idx, weights=env, minlength=bins)
    return np.max(h) - np.median(h), (np.argmax(h) + 0.5) / bins * period


def estimate_key(sr, x, t0, t1):
    nfft = 32768
    seg = x[max(0, int(t0 * sr)):int(t1 * sr)]
    power = np.zeros(nfft // 2 + 1)
    for st in range(0, max(1, len(seg) - nfft), nfft // 2):
        frame = seg[st:st + nfft]
        power += np.abs(np.fft.rfft(frame * np.hanning(len(frame)), nfft)) ** 2
    ch = chroma(np.fft.rfftfreq(nfft, 1.0 / sr), np.sqrt(power), 80, 2000)
    if not np.any(ch):
        return []
    scores = []
    for r in range(12):
        rolled = np.roll(ch, -r)
        scores.append((np.corrcoef(rolled, KEY_MAJOR)[0, 1], NOTE_NAMES[r] + ' major'))
        scores.append((np.corrcoef(rolled, KEY_MINOR)[0, 1], NOTE_NAMES[r] + ' minor'))
    return [{'key': k, 'score': round(float(s), 3)} for s, k in sorted(scores, reverse=True)[:3]]


def analyze(path, bpm_min=65, bpm_max=165):
    sr, x = load_mono(path)
    dur = len(x) / sr
    if dur < 8:
        raise SystemExit(f"error: {path} is only {dur:.1f}s long; at least 8s is needed to estimate a tempo")

    win = int(0.05 * sr)
    energy = np.cumsum(np.concatenate(([0.0], x ** 2)))
    rms = np.sqrt(np.maximum(0, energy[win:] - energy[:-win]) / win)
    audible = np.where(rms > 0.006)[0]
    start, end = audible[0] / sr, audible[-1] / sr

    t, (env, kick, snare) = onset_envelopes(sr, x, [(40, 8000), (45, 130), (1800, 6500)])
    dt = t[1] - t[0]

    # Coarse tempo from autocorrelation of the middle of the song.
    e = env[(t >= dur * 0.18) & (t <= dur * 0.82)]
    e = e - np.mean(e)
    ac = signal.correlate(e, e, mode='full')[len(e) - 1:]
    lags = np.arange(len(ac))
    valid = (lags * dt >= 60.0 / bpm_max) & (lags * dt <= 60.0 / bpm_min)
    coarse = 60.0 / (lags[valid][np.argmax(ac[valid])] * dt)

    # Fine tempo: the one whose beats line up best over the whole song.
    m = (t >= max(5.0, start + 2)) & (t <= min(dur - 5.0, end - 2))
    if np.sum(m) * dt < 4:
        m = (t >= start) & (t <= end)
    ts, es = t[m], env[m]
    best_bpm, best_score, phase = coarse, -1.0, 0.0
    for bpms, bins in ((np.linspace(coarse - 2.5, coarse + 2.5, 1001), 24), (None, 48)):
        for bpm in (np.linspace(best_bpm - 0.15, best_bpm + 0.15, 1201) if bpms is None else bpms):
            score, ph = beat_phase(ts, es, 60.0 / bpm, bins)
            if score > best_score:
                best_bpm, best_score, phase = bpm, score, ph

    # Drift: a steady recording keeps every quarter within a few tens of ms.
    period = 60.0 / best_bpm
    drift = []
    for q in range(4):
        mq = (t >= start + q * (end - start) / 4) & (t <= start + (q + 1) * (end - start) / 4)
        if np.sum(mq) >= 50:
            _, pq = beat_phase(t[mq], env[mq], period, 48)
            drift.append(round(float(((pq - phase + period / 2) % period - period / 2) * 1000)))

    # Kick and snare strength on each beat of four, which hints at where beat 1 is.
    m = (t >= dur * 0.25) & (t <= dur * 0.75)
    beat = np.round((t[m] - phase) / period).astype(int)
    near = np.abs((t[m] - phase) - beat * period) < 0.045

    def strength(envelope, b):
        hits = envelope[m][near & (beat % 4 == b)]
        return round(float(np.mean(hits)), 3) if len(hits) else 0.0

    return {
        'file': path,
        'note': NOTE,
        'durationSec': round(dur, 3),
        'audibleStartSec': round(float(start), 3),
        'audibleEndSec': round(float(end), 3),
        'bpm': round(float(best_bpm), 4),
        'coarseBpm': round(float(coarse), 2),
        'phaseSec': round(float(phase), 4),
        'driftMsPerQuarter': drift,
        # Two windows, because a late key change is common.
        'keyEarly': estimate_key(sr, x, min(start + 5, dur * 0.3), dur * 0.65),
        'keyLate': estimate_key(sr, x, dur * 0.72, max(end - 3, dur * 0.9)),
        'beatsMod4': [{'kick': strength(kick, b), 'snare': strength(snare, b)} for b in range(4)],
    }


def as_text(r):
    def keys(k):
        return ', '.join(f"{i['key']} ({i['score']})" for i in k) or 'unclear'
    return '\n'.join([
        f"FILE: {r['file']}",
        f"  Duration: {r['durationSec']:.2f}s | audible {r['audibleStartSec']:.2f}s - {r['audibleEndSec']:.2f}s",
        f"  Tempo: {r['bpm']:.4f} BPM (coarse {r['coarseBpm']}) | beat phase {r['phaseSec']:.4f}s",
        f"  Drift per quarter: {' '.join(f'{d:+d}ms' for d in r['driftMsPerQuarter'])}",
        f"  Key, 0-65% of the song:   {keys(r['keyEarly'])}",
        f"  Key, 72-100% of the song: {keys(r['keyLate'])}",
        '  Beats mod 4: ' + ' | '.join(f"{i}: kick {b['kick']:.3f} snare {b['snare']:.3f}" for i, b in enumerate(r['beatsMod4'])),
        f"  NOTE: {NOTE}",
    ])


if __name__ == '__main__':
    ap = argparse.ArgumentParser(description=__doc__, epilog=NOTE)
    ap.add_argument('wav', help='WAV file to analyze')
    ap.add_argument('--json', action='store_true', help='print JSON instead of text')
    ap.add_argument('--report', metavar='FILE', help='also write the text report to FILE')
    args = ap.parse_args()
    result = analyze(args.wav)
    emit(result, as_text(result), args.json, args.report)
