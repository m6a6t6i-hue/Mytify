"""Regenerate the synthetic reference cases with FFmpeg's independent ebur128 filter.
No music files or external downloads. Python 3 + ffmpeg on PATH.
"""
import array
import math
import re
import subprocess
import sys

for rate in (44100, 48000, 96000):
    for name, freq, amp, phase, channels in (
        ("mono997", 997, .1, 0, 1),
        ("stereo997", 997, .1, 0, 2),
        ("quarter", rate/4, .8, math.pi/4, 2),
        ("high", rate*.4, .8, .37, 2),
        ("nearNyq", rate*.49, .8, .37, 2),
    ):
        data = array.array("d")
        for i in range(rate*3):
            t = i/rate
            x = amp*min(1, max(0, min(t, 3-t)*100))*math.sin(2*math.pi*freq*t+phase)
            data.extend([x]*channels)
        if sys.byteorder != "little":
            data.byteswap()
        result = subprocess.run(
            ["ffmpeg", "-hide_banner", "-nostats", "-f", "f64le", "-ar", str(rate),
             "-ac", str(channels), "-i", "pipe:0", "-af", "ebur128=peak=true", "-f", "null", "-"],
            input=data.tobytes(), capture_output=True, check=True,
        )
        summary = result.stderr.decode().rsplit("Summary:", 1)[-1]
        print(rate, name, re.findall(r"(?:I:|Peak:)\s*([-\d.]+)", summary))
