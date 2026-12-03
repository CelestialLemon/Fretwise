"""Shared helpers for the play-along analysis scripts."""
import json
import sys

import numpy as np
from scipy.io import wavfile

NOTE_NAMES = ['C', 'C#', 'D', 'D#', 'E', 'F', 'F#', 'G', 'G#', 'A', 'A#', 'B']


def load_mono(path):
    """Returns (sample rate, samples scaled to a peak of 1)."""
    try:
        sr, data = wavfile.read(path)
    except (OSError, ValueError) as e:
        sys.exit(f"error: can't read {path} as a WAV file: {e}")
    if data.ndim > 1:
        data = data.mean(axis=1)
    data = data.astype(np.float64)
    peak = np.max(np.abs(data)) if len(data) else 0
    if peak == 0:
        sys.exit(f"error: {path} is silent or empty")
    return sr, data / peak


def chroma(freqs, spec, fmin, fmax):
    """Energy per pitch class between fmin and fmax, as a unit vector."""
    m = (freqs >= fmin) & (freqs <= fmax)
    midi = 69 + 12 * np.log2(freqs[m] / 440.0)
    near = np.round(midi)
    weight = np.exp(-0.5 * ((midi - near) / 0.25) ** 2)
    ch = np.bincount(near.astype(int) % 12, weights=spec[m] ** 2 * weight, minlength=12)
    norm = np.linalg.norm(ch)
    return ch / norm if norm > 0 else ch


def emit(result, text, as_json, report):
    """Prints JSON or text, and also writes the text to `report` if given."""
    if report:
        with open(report, 'w') as f:
            f.write(text + '\n')
    print(json.dumps(result, indent=2) if as_json else text)
