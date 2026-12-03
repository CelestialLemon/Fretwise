#!/usr/bin/env python3
"""Prints a chord candidate for every beat and bar of a WAV file, as a guide while charting the song by ear."""
import argparse
import math
import sys

import numpy as np

from dsp_common import NOTE_NAMES, chroma, emit, load_mono

NOTE = ("Chord names are noisy major/minor triad guesses, not a transcription. They miss sevenths, sus chords and slash "
        "chords, and vocals or bass runs can mislead them. Check every chord by ear.")
BEATS_PER_BAR = {'2/4': 2, '3/4': 3, '4/4': 4, '6/8': 6}


def triads():
    out = {}
    for r, name in enumerate(NOTE_NAMES):
        for suffix, third in (('', 4), ('m', 3)):
            v = np.zeros(12)
            v[r], v[(r + third) % 12], v[(r + 7) % 12] = 1.0, 0.85, 0.9
            out[name + suffix] = (r, v / np.linalg.norm(v))
    return out


TRIADS = triads()


def played_shape(chord, capo):
    """The shape to finger with a capo on fret `capo` so that `chord` sounds: G sounding with capo 3 is an E shape."""
    if chord == 'N.C.':
        return chord
    root = chord.rstrip('m')
    return NOTE_NAMES[(NOTE_NAMES.index(root) - capo) % 12] + chord[len(root):]


def guess(sr, seg, capo):
    rms = float(np.sqrt(np.mean(seg ** 2))) if len(seg) else 0.0
    if len(seg) < 1024 or rms < 0.012:
        return {'rms': round(rms, 3), 'chord': 'N.C.', 'shape': 'N.C.', 'bass': '-', 'notes': ''}
    nfft = 32768
    seg = seg[:nfft]
    spec = np.abs(np.fft.rfft(seg * np.hanning(len(seg)), nfft))
    freqs = np.fft.rfftfreq(nfft, 1.0 / sr)
    bass = chroma(freqs, spec, 52, 195)
    mid = chroma(freqs, spec, 135, 1800)
    chord = max(TRIADS, key=lambda c: float(np.dot(mid, TRIADS[c][1])) + 0.38 * bass[TRIADS[c][0]])
    return {
        'rms': round(rms, 3),
        'chord': chord,
        'shape': played_shape(chord, capo),
        'bass': NOTE_NAMES[int(np.argmax(bass))],
        'notes': ' '.join(NOTE_NAMES[i] for i in np.argsort(mid)[-3:][::-1] if mid[i] > 0.28),
    }


def audit(path, bpm, phase, time_sig='4/4', capo=0):
    sr, x = load_mono(path)
    per_bar = BEATS_PER_BAR[time_sig]
    beat = 60.0 / bpm
    bar = per_bar * beat
    dur = len(x) / sr

    def segment(t0, length):
        return guess(sr, x[int(t0 * sr):int((t0 + length) * sr)], capo)

    beats = [
        {'beat': k, 'inBar': k % per_bar + 1, 'sec': round(phase + k * beat, 3), **segment(phase + k * beat, beat)}
        for k in range(32) if phase + (k + 1) * beat <= dur
    ]
    bars = []
    for i in range(max(0, int((dur - phase) / bar + 1e-6))):
        t0 = phase + i * bar
        bars.append({'bar': i + 1, 'sec': round(t0, 3), 'halves': [segment(t0, bar / 2), segment(t0 + bar / 2, bar / 2)]})
    return {'file': path, 'note': NOTE, 'bpm': bpm, 'phaseSec': phase, 'timeSig': time_sig, 'capo': capo, 'firstBeats': beats, 'bars': bars}


def as_text(r):
    capo = r['capo']

    def label(g):
        return f"{g['chord']:4s} -> {g['shape']:4s}" if capo else f"{g['chord']:4s}"

    lines = [f"=== {r['file']} | {r['bpm']} BPM | {r['timeSig']} | bar 1 at {r['phaseSec']:.4f}s | "
             + (f"capo {capo}: sounding chord -> shape to play ===" if capo else "no capo ===")]
    lines.append('-- First beats, to find where bar 1 really starts --')
    for b in r['firstBeats']:
        lines.append(f"  beat {b['beat'] + 1:2d} ({b['inBar']} of bar) [{b['sec']:6.2f}s] level {b['rms']:.3f}  {label(b)}  bass {b['bass']:2s}  notes {b['notes']}")
    lines.append('-- Every bar, in two halves (!! = the halves differ) --')
    for b in r['bars']:
        h1, h2 = b['halves']
        flag = '  ' if h1['chord'] == h2['chord'] else '!!'
        lines.append(f"  bar {b['bar']:3d} [{int(b['sec'] // 60)}:{b['sec'] % 60:05.2f}] {flag} {label(h1)} (bass {h1['bass']:2s}) | {label(h2)} (bass {h2['bass']:2s})")
    lines.append(f'NOTE: {NOTE}')
    return '\n'.join(lines)


def finite(text):
    """An argparse type: a float that isn't nan or inf."""
    try:
        value = float(text)
    except ValueError:
        value = math.nan
    if not math.isfinite(value):
        raise argparse.ArgumentTypeError(f'must be a finite number, not {text!r}')
    return value


if __name__ == '__main__':
    ap = argparse.ArgumentParser(description=__doc__, epilog=NOTE)
    ap.add_argument('--wav', required=True, help='WAV file to analyze')
    ap.add_argument('--bpm', type=finite, required=True, help='beats per minute; for 6/8, eighth notes per minute')
    ap.add_argument('--phase', type=finite, required=True, help='seconds at which bar 1 starts')
    ap.add_argument('--time-sig', choices=sorted(BEATS_PER_BAR), default='4/4')
    ap.add_argument('--capo', type=int, default=0, help='also show the shape to play with a capo on this fret')
    ap.add_argument('--json', action='store_true', help='print JSON instead of text')
    ap.add_argument('--report', metavar='FILE', help='also write the text report to FILE')
    args = ap.parse_args()
    if not 20 <= args.bpm <= 400:
        sys.exit('error: --bpm must be between 20 and 400')
    if args.phase < 0:
        sys.exit('error: --phase must not be negative')
    if not 0 <= args.capo <= 11:
        sys.exit('error: --capo must be between 0 and 11')
    result = audit(args.wav, args.bpm, args.phase, args.time_sig, args.capo)
    emit(result, as_text(result), args.json, args.report)
