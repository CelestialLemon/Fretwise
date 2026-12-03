"""Synthesizes a plucked-chord backing track for the example chart, so the tests need no recording."""
import json
import sys

import numpy as np
from scipy.io import wavfile

SR = 44100
NOTES = {'C': 0, 'C#': 1, 'D': 2, 'D#': 3, 'E': 4, 'F': 5, 'F#': 6, 'G': 7, 'G#': 8, 'A': 9, 'A#': 10, 'B': 11}

chart = json.load(open(sys.argv[1]))
beat = 60.0 / chart['bpm']
x = np.zeros(int(chart['durationSec'] * SR))
t = np.arange(int(beat * SR)) / SR
for event in chart['events']:
    minor = event['c'].endswith('m')
    root = 36 + NOTES[event['c'].rstrip('m')]
    midi = [root, root + 12, root + (15 if minor else 16), root + 19, root + 24]
    for k in range(int(event['n'])):  # One strum per beat, with a click so the tempo is easy to find.
        strum = sum(np.sin(2 * np.pi * 440 * 2 ** ((m - 69) / 12) * t) for m in midi) * np.exp(-4 * t)
        strum += 2 * np.sin(2 * np.pi * 3000 * t) * np.exp(-200 * t)
        at = int((chart['bar1StartSec'] + (event['b'] + k) * beat) * SR)
        n = min(len(t), len(x) - at)
        x[at:at + n] += strum[:n]
wavfile.write(sys.argv[2], SR, (x / np.max(np.abs(x)) * 30000).astype(np.int16))
