#!/usr/bin/env python3
"""Generate H.264/H.265 Annex-B frame packets for the desktop JVM WebSocket harness.

Uses ffmpeg to encode a synthetic portrait test clip into MP4, then converts the
MP4 sample table into the exact 9-byte-header binary packet format used by
CastService (flags + int64 pts + Annex-B access unit).
"""
import base64
import json
import os
import struct
import subprocess
import sys
import tempfile

CONTAINERS = {b"moov", b"trak", b"mdia", b"minf", b"stbl", b"dinf", b"edts"}


def boxes(data, start, end):
    out = []
    i = start
    while i + 8 <= end:
        size = struct.unpack(">I", data[i:i + 4])[0]
        typ = data[i + 4:i + 8]
        hdr = 8
        if size == 1:
            size = struct.unpack(">Q", data[i + 8:i + 16])[0]
            hdr = 16
        elif size == 0:
            size = end - i
        if size < hdr or i + size > end:
            break
        out.append((typ, i + hdr, i + size))
        i += size
    return out


def child(data, start, end, typ):
    for t, a, b in boxes(data, start, end):
        if t == typ:
            return a, b
    return None


def split_avcc(sample, nal_len):
    nals = []
    i = 0
    n = len(sample)
    while i + nal_len <= n:
        if nal_len == 4:
            l = struct.unpack(">I", sample[i:i + 4])[0]
        elif nal_len == 2:
            l = struct.unpack(">H", sample[i:i + 2])[0]
        elif nal_len == 1:
            l = sample[i]
        else:
            l = 0
        i += nal_len
        if l <= 0 or i + l > n:
            break
        nals.append(sample[i:i + l])
        i += l
    return nals


def to_annexb(sample, nal_len):
    out = bytearray()
    for nal in split_avcc(sample, nal_len):
        out += b"\x00\x00\x00\x01" + nal
    return bytes(out)


def parse_mp4(path, codec):
    with open(path, "rb") as f:
        data = f.read()
    moov = child(data, 0, len(data), b"moov")
    if not moov:
        raise RuntimeError("no moov")
    trak_found = None
    for t, a, b in boxes(data, moov[0], moov[1]):
        if t != b"trak":
            continue
        hdlr = None
        mdia = child(data, a, b, b"mdia")
        if not mdia:
            continue
        h = child(data, mdia[0], mdia[1], b"hdlr")
        if h and data[h[0] + 8:h[0] + 12] == b"vide":
            trak_found = (a, b)
            break
    if not trak_found:
        raise RuntimeError("no video trak")
    mdia = child(data, trak_found[0], trak_found[1], b"mdia")
    minf = child(data, mdia[0], mdia[1], b"minf")
    stbl = child(data, minf[0], minf[1], b"stbl")

    def stbl_child(typ):
        return child(data, stbl[0], stbl[1], typ)

    stsd = stbl_child(b"stsd")
    entry_start = stsd[0] + 8  # version/flags + entry_count
    entry_size, entry_type = struct.unpack(">I4s", data[entry_start:entry_start + 8])
    entry_end = entry_start + entry_size
    width, height = struct.unpack(">HH", data[entry_start + 8 + 24:entry_start + 8 + 28])
    sample_children = boxes(data, entry_start + 8 + 78, entry_end)
    conf = None
    for t, a, b in sample_children:
        if t in (b"avcC", b"hvcC"):
            conf = (t, data[a:b])
            break
    if conf is None:
        raise RuntimeError("no avcC/hvcC")
    conf_type, conf_data = conf

    if conf_type == b"avcC":
        nal_len = (conf_data[4] & 0x03) + 1
        sps_list = []
        pps_list = []
        p = 5
        nsps = conf_data[p] & 0x1F
        p += 1
        for _ in range(nsps):
            l = struct.unpack(">H", conf_data[p:p + 2])[0]
            p += 2
            sps_list.append(conf_data[p:p + l])
            p += l
        npps = conf_data[p]
        p += 1
        for _ in range(npps):
            l = struct.unpack(">H", conf_data[p:p + 2])[0]
            p += 2
            pps_list.append(conf_data[p:p + l])
            p += l
        csd0 = b"".join(b"\x00\x00\x00\x01" + x for x in sps_list)
        csd1 = b"".join(b"\x00\x00\x00\x01" + x for x in pps_list)
    else:
        # HEVC decoder configuration record
        nal_len = (conf_data[21] & 0x03) + 1
        num_arrays = conf_data[22]
        p = 23
        param = []
        for _ in range(num_arrays):
            hdr = conf_data[p]
            p += 1
            nal_type = hdr & 0x3F
            count = struct.unpack(">H", conf_data[p:p + 2])[0]
            p += 2
            for _ in range(count):
                l = struct.unpack(">H", conf_data[p:p + 2])[0]
                p += 2
                param.append((nal_type, conf_data[p:p + l]))
                p += l
        # VPS (32), SPS (33), PPS (34) all go into csd0
        csd0 = b"".join(b"\x00\x00\x00\x01" + d for t, d in param if t in (32, 33))
        csd0 += b"".join(b"\x00\x00\x00\x01" + d for t, d in param if t == 34)
        csd1 = b""

    stsz_a, stsz_b = stbl_child(b"stsz")
    sample_size = struct.unpack(">I", data[stsz_a + 4:stsz_a + 8])[0]
    sample_count = struct.unpack(">I", data[stsz_a + 8:stsz_a + 12])[0]
    if sample_size != 0:
        sizes = [sample_size] * sample_count
    else:
        sizes = list(struct.unpack(">" + "I" * sample_count, data[stsz_a + 12:stsz_a + 12 + 4 * sample_count]))

    stsc_a, stsc_b = stbl_child(b"stsc")
    stsc_count = struct.unpack(">I", data[stsc_a + 4:stsc_a + 8])[0]
    stsc = []
    for i in range(stsc_count):
        first_chunk, per_chunk, _desc = struct.unpack(">III", data[stsc_a + 8 + i * 12:stsc_a + 20 + i * 12])
        stsc.append((first_chunk, per_chunk))

    stco = stbl_child(b"stco")
    chunk_offsets = []
    if stco:
        n = struct.unpack(">I", data[stco[0] + 4:stco[0] + 8])[0]
        chunk_offsets = list(struct.unpack(">" + "I" * n, data[stco[0] + 8:stco[0] + 8 + 4 * n]))
    else:
        co64 = stbl_child(b"co64")
        n = struct.unpack(">I", data[co64[0] + 4:co64[0] + 8])[0]
        chunk_offsets = list(struct.unpack(">" + "Q" * n, data[co64[0] + 8:co64[0] + 8 + 8 * n]))

    key_samples = set()
    stss = stbl_child(b"stss")
    if stss:
        n = struct.unpack(">I", data[stss[0] + 4:stss[0] + 8])[0]
        key_samples = set(struct.unpack(">" + "I" * n, data[stss[0] + 8:stss[0] + 8 + 4 * n]))
    else:
        key_samples = set(range(1, sample_count + 1))

    frames = []
    sample_idx = 0
    chunk_count = len(chunk_offsets)
    for ci in range(chunk_count):
        chunk_no = ci + 1
        per_chunk = None
        for idx, (first_chunk, n) in enumerate(stsc):
            if first_chunk <= chunk_no:
                per_chunk = n
            else:
                break
        if per_chunk is None:
            per_chunk = 1
        off = chunk_offsets[ci]
        for _ in range(per_chunk):
            if sample_idx >= sample_count:
                break
            size = sizes[sample_idx]
            sample = data[off:off + size]
            off += size
            sample_idx += 1
            annex = to_annexb(sample, nal_len)
            key = (sample_idx in key_samples)
            frames.append((key, annex))
    if not frames:
        raise RuntimeError("no samples parsed")
    return {
        "width": width,
        "height": height,
        "csd0": csd0,
        "csd1": csd1,
        "frames": frames,
        "nal_len": nal_len,
    }


def encode_clip(codec, out_mp4, size="960x2112"):
    if codec == "avc":
        vcodec = ["-c:v", "libx264", "-preset", "ultrafast", "-profile:v", "main",
                  "-pix_fmt", "yuv420p", "-bf", "0", "-g", "15", "-keyint_min", "15",
                  "-sc_threshold", "0", "-x264-params", "repeat-headers=0"]
    else:
        vcodec = ["-c:v", "libx265", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                  "-bf", "0", "-g", "15", "-keyint_min", "15", "-sc_threshold", "0",
                  "-tag:v", "hvc1", "-x265-params",
                  "keyint=15:min-keyint=15:scenecut=0:bframes=0:repeat-headers=0:log-level=error"]
    cmd = ["ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
           "-f", "lavfi", "-i", "testsrc2=size=%s:rate=30" % size,
           "-t", "1.2"] + vcodec + [
        "-movflags", "+faststart", out_mp4]
    subprocess.run(cmd, check=True)


def main():
    codec = sys.argv[1] if len(sys.argv) > 1 else "avc"
    out_dir = sys.argv[2]
    size = sys.argv[3] if len(sys.argv) > 3 else "960x2112"
    os.makedirs(out_dir, exist_ok=True)
    with tempfile.TemporaryDirectory() as td:
        mp4 = os.path.join(td, "clip.mp4")
        encode_clip(codec, mp4, size)
        info = parse_mp4(mp4, codec)
    frames = info["frames"]
    with open(os.path.join(out_dir, "frames.bin"), "wb") as f:
        f.write(struct.pack(">I", len(frames)))
        for key, payload in frames:
            f.write(struct.pack(">B I", 1 if key else 0, len(payload)))
            f.write(payload)
    config = {
        "type": "config",
        "codec": codec,
        "width": info["width"],
        "height": info["height"],
        "fps": 30,
        "csd0": base64.b64encode(info["csd0"]).decode("ascii"),
    }
    if info["csd1"]:
        config["csd1"] = base64.b64encode(info["csd1"]).decode("ascii")
    with open(os.path.join(out_dir, "config.json"), "w", encoding="utf-8") as f:
        json.dump(config, f)
    print(json.dumps({
        "codec": codec,
        "dir": out_dir,
        "width": info["width"],
        "height": info["height"],
        "frames": len(frames),
        "keyframes": sum(1 for k, _ in frames if k),
        "first_key": frames[0][0],
        "first_len": len(frames[0][1]),
    }, ensure_ascii=False))


if __name__ == "__main__":
    main()