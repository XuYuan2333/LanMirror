#!/usr/bin/env python3
"""Generate raw AAC frames (as sent by scrcpy-server) for the desktop harness.

Output directory:
  config.json  {"codec":"aac","sampleRate":48000,"channels":2,"csd0":<base64 ASC>}
  frames.bin   int32 count, then repeated [int32 length][raw AAC access unit]

Usage: python3 tools/make_audio_fixture.py <outDir> [seconds]
"""
import base64
import json
import os
import struct
import subprocess
import sys
import tempfile


def parse_adts(data):
    frames = []
    i = 0
    n = len(data)
    asc = None
    while i + 7 <= n:
        if data[i] != 0xFF or (data[i + 1] & 0xF0) != 0xF0:
            i += 1
            continue
        protection_absent = data[i + 1] & 1
        profile = (data[i + 2] >> 6) & 0x03
        freq_idx = (data[i + 2] >> 2) & 0x0F
        chan = ((data[i + 2] & 1) << 2) | ((data[i + 3] >> 6) & 0x03)
        frame_len = ((data[i + 3] & 0x03) << 11) | (data[i + 4] << 3) | ((data[i + 5] >> 5) & 0x07)
        if frame_len < 7 or i + frame_len > n:
            i += 1
            continue
        header_len = 7 if protection_absent else 9
        payload = data[i + header_len:i + frame_len]
        if payload:
            frames.append(payload)
            if asc is None:
                aot = profile + 1
                b0 = (aot << 3) | (freq_idx >> 1)
                b1 = ((freq_idx & 1) << 7) | (chan << 3)
                asc = bytes([b0, b1])
        i += frame_len
    return frames, asc


def main():
    out_dir = sys.argv[1] if len(sys.argv) > 1 else "/tmp/jvmtest/audio"
    seconds = float(sys.argv[2]) if len(sys.argv) > 2 else 10.0
    os.makedirs(out_dir, exist_ok=True)
    with tempfile.TemporaryDirectory() as td:
        aac = os.path.join(td, "tone.aac")
        pattern = sys.argv[3] if len(sys.argv) > 3 else "tone"
        if pattern == "gap":
            # 3.5 s silence, 2 s tone, repeating (silence -> tone onset test).
            src = ("aevalsrc=0.5*sin(2*PI*440*t)*between(mod(t\\,5.5)\\,3.5\\,5.5)"
                   ":s=48000:d=%s" % seconds)
        else:
            src = "sine=frequency=440:sample_rate=48000:duration=%s" % seconds
        cmd = ["ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
               "-f", "lavfi", "-i", src,
               "-ac", "2", "-c:a", "aac", "-b:a", "96k", "-f", "adts", aac]
        subprocess.run(cmd, check=True)
        with open(aac, "rb") as f:
            data = f.read()
    frames, asc = parse_adts(data)
    if not frames or not asc:
        raise SystemExit("no AAC frames parsed")
    with open(os.path.join(out_dir, "frames.bin"), "wb") as f:
        f.write(struct.pack(">I", len(frames)))
        for p in frames:
            f.write(struct.pack(">I", len(p)))
            f.write(p)
    cfg = {"codec": "aac", "sampleRate": 48000, "channels": 2,
           "csd0": base64.b64encode(asc).decode("ascii")}
    with open(os.path.join(out_dir, "config.json"), "w", encoding="utf-8") as f:
        json.dump(cfg, f)
    print(json.dumps({"frames": len(frames), "asc": asc.hex(), "first": len(frames[0])}))


if __name__ == "__main__":
    main()