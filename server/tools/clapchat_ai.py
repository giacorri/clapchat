#!/usr/bin/env python3
"""Clapchat AI helper: speech to text and subject tracking for the companion server.

Subcommands print one JSON document on stdout; progress goes to stderr as "PROGRESS <0..1>" lines.

  check                    which features work with the installed packages
  transcribe --audio F...  word timestamps with faster-whisper (16 kHz mono 16-bit WAV input)
  track --video F ...      where the main person is over time (YOLOX), or the best still view of a scene without one
  matte --video F ... -- ENCODER ARGS
                           the person cut out of each frame with Robust Video Matting (ONNX), composited over a
                           transparent, blurred or coloured background and piped into ffmpeg
  lock --video F ... -- ENCODER ARGS
                           each frame moved so a picked subject stays in the same place, with OpenCV, piped into ffmpeg
"""
import argparse
import json
import subprocess
import sys


def progress(fraction):
    print(f"PROGRESS {max(0.0, min(1.0, fraction)):.4f}", file=sys.stderr, flush=True)


def emit(doc):
    json.dump(doc, sys.stdout)
    sys.stdout.write("\n")
    sys.stdout.flush()


def cmd_check(_args):
    doc = {"whisper": False, "opencv": False, "versions": {}, "errors": {}}
    try:
        import ctranslate2
        import faster_whisper
        doc["whisper"] = True
        doc["versions"]["faster_whisper"] = faster_whisper.__version__
        doc["versions"]["ctranslate2"] = ctranslate2.__version__
        doc["cuda_devices"] = ctranslate2.get_cuda_device_count()
    except Exception as e:  # noqa: BLE001 - any import failure means "not available"
        doc["errors"]["whisper"] = str(e)
    try:
        import cv2
        import numpy
        doc["opencv"] = True
        doc["versions"]["opencv"] = cv2.__version__
        doc["versions"]["numpy"] = numpy.__version__
    except Exception as e:  # noqa: BLE001
        doc["errors"]["opencv"] = str(e)
    doc["matte"] = False
    try:
        import onnxruntime
        doc["versions"]["onnxruntime"] = onnxruntime.__version__
        doc["matte_providers"] = onnxruntime.get_available_providers()
        doc["matte"] = doc["opencv"]
    except Exception as e:  # noqa: BLE001
        doc["errors"]["matte"] = str(e)
    doc["ok"] = doc["whisper"] and doc["opencv"]
    emit(doc)


# --- transcribe -------------------------------------------------------------------------------

# Whisper leaves out hesitations unless the prompt shows them.
FILLER_PROMPTS = {
    "it": "Ehm, allora... eh, cioè, mmm, praticamente, ehm, sì.",
    "en": "Umm, let me think like, hmm... Okay, uh, here's what I'm, like, thinking.",
}


def load_wav(path):
    import wave

    import numpy as np
    with wave.open(path, "rb") as w:
        if w.getframerate() != 16000 or w.getnchannels() != 1 or w.getsampwidth() != 2:
            raise SystemExit(f"{path}: expected 16 kHz mono 16-bit WAV")
        data = w.readframes(w.getnframes())
    return np.frombuffer(data, dtype=np.int16).astype(np.float32) / 32768.0


def tighten(words, audio):
    """Whisper stretches a word over the silence before it (the first word often starts at 0).
    Move each word's edges to where the sound actually is, from a 10 ms loudness envelope."""
    import numpy as np
    hop = 160
    n = len(audio) // hop
    if n == 0:
        return
    db = 10 * np.log10((audio[: n * hop].reshape(n, hop) ** 2).mean(axis=1) + 1e-10)
    threshold = max(np.percentile(db, 10) + 10, np.percentile(db, 90) - 35)
    loud = db >= threshold
    for w in words:
        a, b = int(w["start"] * 100), min(n, int(np.ceil(w["end"] * 100)))
        if b - a <= 5:
            continue
        hits = np.nonzero(loud[a:b])[0]
        if len(hits) == 0:
            continue
        start = max(w["start"], (a + hits[0]) / 100 - 0.03)
        end = min(w["end"], (a + hits[-1] + 1) / 100 + 0.05)
        if end - start >= 0.05:
            w["start"], w["end"] = round(start, 3), round(end, 3)


def cmd_transcribe(args):
    from faster_whisper import WhisperModel

    model = WhisperModel(
        args.model, device=args.device, compute_type=args.compute_type,
        download_root=args.model_dir or None, cpu_threads=args.threads,
    )
    progress(0.05)
    audios = [load_wav(a) for a in args.audio]
    total = sum(len(a) for a in audios) / 16000.0 or 1.0
    done = 0.0
    results = []
    for audio in audios:
        duration = len(audio) / 16000.0
        if duration < 0.1:
            results.append({"language": args.language, "duration": duration, "words": []})
            continue
        language = args.language
        prompt = None
        if args.fillers:
            if language is None:
                language, _, _ = model.detect_language(audio)
            prompt = FILLER_PROMPTS.get(language)
        segments, info = model.transcribe(
            audio, language=language, word_timestamps=True, initial_prompt=prompt,
            vad_filter=False, condition_on_previous_text=False, beam_size=5,
        )
        words = []
        for seg in segments:
            for w in seg.words or []:
                text = w.word.strip()
                if text:
                    words.append({"text": text, "start": round(w.start, 3), "end": round(w.end, 3), "p": round(w.probability, 3)})
            progress(0.05 + 0.95 * (done + min(seg.end, duration)) / total)
        tighten(words, audio)
        done += duration
        results.append({"language": info.language, "duration": duration, "words": words})
    progress(1.0)
    emit({"results": results})


def model_file(path, model_dir, folder, url, sha256):
    """An ONNX model: the configured file, or the release one downloaded once into model_dir/folder and checked."""
    import hashlib
    import os
    import urllib.request
    if path:
        return path
    folder = os.path.join(model_dir or os.path.join(os.path.expanduser("~"), ".cache", "clapchat"), folder)
    target = os.path.join(folder, url.rsplit("/", 1)[1])
    if os.path.exists(target):
        return target
    os.makedirs(folder, exist_ok=True)
    tmp = target + ".part"
    urllib.request.urlretrieve(url, tmp)
    with open(tmp, "rb") as f:
        digest = hashlib.sha256(f.read()).hexdigest()
    if digest != sha256:
        os.remove(tmp)
        raise SystemExit("A model did not download correctly")
    os.replace(tmp, target)
    return target


# --- track ------------------------------------------------------------------------------------

def crop_filter(box):
    """The ffmpeg crop for [left, top, right, bottom] in fractions of the picture."""
    if not box:
        return ""
    left, top, right, bottom = box
    return f",crop=iw*{right - left:.6f}:ih*{bottom - top:.6f}:iw*{left:.6f}:ih*{top:.6f}"


def frames(args, width, height):
    """Frames of the window, [args.fps] per second, as BGR arrays width x height, decoded by ffmpeg."""
    import numpy as np
    cmd = [args.ffmpeg, "-v", "error", "-ss", f"{args.start:.3f}", "-t", f"{args.end - args.start:.3f}", "-i", args.video,
           "-an", "-vf", f"fps={args.fps}{crop_filter(args.crop)},scale={width}:{height}", "-f", "rawvideo", "-pix_fmt", "bgr24", "-"]
    size = width * height * 3
    with subprocess.Popen(cmd, stdout=subprocess.PIPE) as p:
        while True:
            buf = p.stdout.read(size)
            if len(buf) < size:
                break
            yield np.frombuffer(buf, dtype=np.uint8).reshape(height, width, 3)
        if p.wait() != 0:
            raise SystemExit("ffmpeg could not read the video")


# YOLOX-tiny (Ge et al. 2021), Apache-2.0, https://github.com/Megvii-BaseDetection/YOLOX: people from any side and far away.
YOLOX_URL = "https://github.com/Megvii-BaseDetection/YOLOX/releases/download/0.1.1rc0/yolox_tiny.onnx"
YOLOX_SHA256 = "427cc366d34e27ff7a03e2899b5e3671425c262ea2291f88bb942bc1cc70b0f7"
YOLOX_SIDE = 416
# A person counts as in the clip when seen in this share of it.
MIN_PRESENCE = 0.15
# A stretch without the person this long at either end of the clip is framed on the scene instead.
SCENE_AFTER_S = 2.0


def people_finder(session):
    """A function from a BGR frame to its people, as (left, top, right, bottom, confidence) in fractions of the frame."""
    import cv2
    import numpy as np
    side = YOLOX_SIDE
    cells, strides = [], []
    for stride in (8, 16, 32):
        y, x = np.mgrid[:side // stride, :side // stride]
        cells.append(np.stack((x, y), 2).reshape(-1, 2))
        strides.append(np.full((x.size, 1), stride))
    cells, strides = np.concatenate(cells), np.concatenate(strides)
    name = session.get_inputs()[0].name

    def find(frame):
        h, w = frame.shape[:2]
        fit = side / max(w, h)
        fw, fh = max(1, round(w * fit)), max(1, round(h * fit))
        pad = np.full((side, side, 3), 114, np.uint8)
        pad[:fh, :fw] = cv2.resize(frame, (fw, fh), interpolation=cv2.INTER_AREA if fit < 1 else cv2.INTER_LINEAR)
        out = session.run(None, {name: pad.transpose(2, 0, 1)[None].astype(np.float32)})[0][0]
        conf = out[:, 4] * out[:, 5]  # objectness x the "person" class
        keep = conf > 0.3
        if not keep.any():
            return []
        conf = conf[keep]
        size = np.exp(out[keep, 2:4]) * strides[keep]
        corner = (out[keep, :2] + cells[keep]) * strides[keep] - size / 2
        kept = cv2.dnn.NMSBoxes(np.hstack((corner, size)).tolist(), conf.tolist(), 0.3, 0.5)
        people = []
        for k in kept:
            left, top = corner[k] / (fw, fh)
            right, bottom = (corner[k] + size[k]) / (fw, fh)
            left, top, right, bottom = max(0.0, left), max(0.0, top), min(1.0, right), min(1.0, bottom)
            # The hands, arms and legs of whoever wears the camera come up from the bottom edge.
            if bottom > 0.96 and top > 0.6:
                continue
            if right > left and bottom > top:
                people.append((float(left), float(top), float(right), float(bottom), float(conf[k])))
        return people

    return find


def main_person(found, fps):
    """
    The one person a clip is about: the chain of detections, one a frame at most, with the most confidence and size
    and the least jumping, over the whole clip. Someone passing by never takes over for a moment. One box or None per frame.
    """
    import math
    back = max(1, int(round(3 * fps)))
    nodes = []  # frame, box, total, previous
    by_frame = []
    for i, people in enumerate(found):
        row = []
        for box in people:
            x, y, h = (box[0] + box[2]) / 2, (box[1] + box[3]) / 2, box[3] - box[1]
            best, prev = 0.0, None
            for k in range(max(0, i - back), i):
                gap = (i - k) / fps
                for n in by_frame[k]:
                    b = nodes[n][1]
                    away = math.hypot(x - (b[0] + b[2]) / 2, y - (b[1] + b[3]) / 2)
                    cost = 4 * max(0.0, away - 0.05 - 0.6 * gap) + 0.5 * abs(math.log(h / (b[3] - b[1]))) + 0.3 * (gap - 1 / fps)
                    if nodes[n][2] - cost > best:
                        best, prev = nodes[n][2] - cost, n
            row.append(len(nodes))
            nodes.append((i, box, best + box[4] * math.sqrt(h), prev))
        by_frame.append(row)
    path = [None] * len(found)
    if not nodes:
        return path
    n = max(range(len(nodes)), key=lambda k: nodes[k][2])
    while n is not None:
        path[nodes[n][0]] = nodes[n][1]
        n = nodes[n][3]
    seen = [b for b in path if b is not None]
    if len(seen) < max(3, MIN_PRESENCE * len(found)) or sum(b[4] for b in seen) / len(seen) < 0.5:
        return [None] * len(found)
    return path


def interest(frame):
    """Where the eye goes in a still frame (Hou & Zhang 2007), as a 64x64 map that sums to 1."""
    import cv2
    import numpy as np
    small = cv2.resize(cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY), (64, 64), interpolation=cv2.INTER_AREA).astype(np.float32)
    f = np.fft.fft2(small)
    log_amp = np.log(np.abs(f) + 1e-6)
    residual = log_amp - cv2.blur(log_amp, (3, 3))
    sal = np.abs(np.fft.ifft2(np.exp(residual + 1j * np.angle(f)))) ** 2
    sal = cv2.GaussianBlur(sal.astype(np.float32), (9, 9), 2.5)
    # The transform wraps around, which lights up the borders; the bottom holds the skis and hands of whoever films.
    sal[:3] = sal[-16:] = 0
    sal[:, :3] = sal[:, -3:] = 0
    return sal / max(float(sal.sum()), 1e-9)


def best_view(maps, axis, window):
    """The one place for a view of [window] of the picture that holds the most interest; the centre unless another is clearly better."""
    import numpy as np
    if not maps:
        return 0.5
    profile = np.mean(maps, axis=0).sum(axis=0 if axis == "x" else 1)
    total = np.concatenate(([0.0], np.cumsum(profile)))
    edges = np.arange(65) / 64

    def held(at):
        return float(np.interp(at + window / 2, edges, total) - np.interp(at - window / 2, edges, total))

    room = max(0.0, 0.5 - window / 2)
    at = max((0.5 + room * k / 16 for k in range(-16, 17)), key=lambda p: held(p) - 0.05 * abs(p - 0.5) / max(room, 1e-9))
    return at if held(at) > 1.1 * held(0.5) else 0.5


def cmd_track(args):
    width = 416
    height = max(2, int(round(width * args.height / args.width / 2)) * 2)
    if height > width:
        width, height = max(2, int(round(416 * args.width / args.height / 2)) * 2), 416
    find = people_finder(onnx_session(model_file(args.model, args.model_dir, "yolox", YOLOX_URL, YOLOX_SHA256), "cpu", args.threads))
    expected = max(1, int((args.end - args.start) * args.fps))
    found, maps = [], []
    for frame in frames(args, width, height):
        found.append(find(frame))
        maps.append(interest(frame))
        progress(min(0.99, len(found) / expected))

    n = len(found)
    path = main_person(found, args.fps)
    seen = [i for i, b in enumerate(path) if b is not None]
    at = [None] * n
    for i in seen:
        left, top, right, bottom, _ = path[i]
        # Upright, the head and chest matter more than the feet.
        at[i] = (left + right) / 2 if args.axis == "x" else top + 0.4 * (bottom - top)
    alone = [range(0, n)] if not seen else [range(0, seen[0]), range(seen[-1] + 1, n)]
    for part in alone:
        if len(part) and (not seen or len(part) >= SCENE_AFTER_S * args.fps):
            view = best_view([maps[i] for i in part], args.axis, args.window)
            for i in part:
                at[i] = view
    progress(1.0)
    emit({"method": "person" if seen else "scene", "fps": args.fps,
          "samples": [{"at": None if a is None else round(a, 4), "seen": path[i] is not None} for i, a in enumerate(at)]})


# --- matte ------------------------------------------------------------------------------------

# Robust Video Matting (Lin et al. 2021), MobileNetV3 variant: GPL-3.0, https://github.com/PeterL1n/RobustVideoMatting
RVM_URL = "https://github.com/PeterL1n/RobustVideoMatting/releases/download/v1.0.0/rvm_mobilenetv3_fp32.onnx"
RVM_SHA256 = "88d4531297118f595bf2fd60f6f566aec2e559393802d1f436c380f0cbbd2828"


def onnx_session(model, device, threads):
    import onnxruntime as ort
    opts = ort.SessionOptions()
    if threads:
        opts.intra_op_num_threads = threads
    available = ort.get_available_providers()
    preferred = [] if device == "cpu" else [p for p in ("CUDAExecutionProvider", "CoreMLExecutionProvider") if p in available]
    for providers in ([*preferred, "CPUExecutionProvider"], ["CPUExecutionProvider"]):
        try:
            return ort.InferenceSession(model, sess_options=opts, providers=providers)
        except Exception:  # noqa: BLE001 - an accelerator that cannot load the model: try the CPU
            if providers == ["CPUExecutionProvider"]:
                raise
    raise SystemExit("unreachable")


def cmd_matte(args):
    import time

    import cv2
    import numpy as np
    w, h = args.width, args.height
    session = onnx_session(model_file(args.model, args.model_dir, "rvm", RVM_URL, RVM_SHA256), args.device, args.threads)
    # The network works on a copy about 450 px across and refines the edges at full size (RVM's guidance: 0.25 at 1080p).
    ratio = np.array([min(1.0, 448.0 / max(w, h))], dtype=np.float32)
    rec = [np.zeros((1, 1, 1, 1), dtype=np.float32)] * 4
    clear = args.backdrop == "clear"
    if args.backdrop == "color":
        c = args.color.lstrip("#")
        backdrop = np.array([int(c[i:i + 2], 16) for i in (0, 2, 4)], dtype=np.float32).reshape(1, 1, 3) / 255.0
    decode = [args.ffmpeg, "-v", "error", "-ss", f"{args.start:.6f}", "-t", f"{args.end - args.start:.6f}", "-i", args.video,
              "-an", "-vf", f"fps={args.fps},scale={w}:{h},format=rgb24", "-f", "rawvideo", "-pix_fmt", "rgb24", "-"]
    encode = [args.ffmpeg, "-y", "-v", "error", "-f", "rawvideo", "-pix_fmt", "rgba" if clear else "rgb24", "-s", f"{w}x{h}",
              "-r", args.fps, "-i", "-", *args.encoder]
    expected = max(1, round((args.end - args.start) * eval_rate(args.fps)))
    size = w * h * 3
    n = 0
    spent = 0.0
    with subprocess.Popen(decode, stdout=subprocess.PIPE) as src, subprocess.Popen(encode, stdin=subprocess.PIPE) as out:
        while True:
            buf = src.stdout.read(size)
            if len(buf) < size:
                break
            frame = np.frombuffer(buf, dtype=np.uint8).reshape(h, w, 3)
            started = time.monotonic()
            x = (frame.astype(np.float32) / 255.0).transpose(2, 0, 1)[None]
            fgr, pha, *rec = session.run(None, {"src": x, "r1i": rec[0], "r2i": rec[1], "r3i": rec[2], "r4i": rec[3], "downsample_ratio": ratio})
            fgr = fgr[0].transpose(1, 2, 0)
            a = pha[0, 0][..., None]
            if clear:
                # Straight alpha; the colour under fully clear pixels is zeroed so it compresses and never leaks.
                rgb = np.where(a > 1.0 / 255.0, fgr, 0.0)
                pixels = np.concatenate([rgb, a], axis=2)
            else:
                if args.backdrop == "blur":
                    sigma = max(w, h) * 0.02
                    behind = cv2.GaussianBlur(frame, (0, 0), sigma).astype(np.float32) / 255.0 * 0.78
                else:
                    behind = backdrop
                pixels = fgr * a + behind * (1.0 - a)
            spent += time.monotonic() - started
            out.stdin.write((np.clip(pixels, 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8).tobytes())
            n += 1
            if n % 5 == 0:
                progress(n / expected)
        out.stdin.close()
        if out.wait() != 0:
            raise SystemExit("ffmpeg could not write the result")
        if src.wait() != 0:
            raise SystemExit("ffmpeg could not read the video")
    if n == 0:
        raise SystemExit("No picture found in this clip")
    emit({"frames": n, "provider": session.get_providers()[0], "msPerFrame": round(1000.0 * spent / n, 1)})


# --- lock -------------------------------------------------------------------------------------

# Longest side of the picture the subject is tracked on; positions are found to a fraction of a pixel there.
LOCK_TRACK_SIDE = 960
# Beyond this zoom the picture falls apart: a subject that wanders further is steadied and followed instead.
LOCK_MAX_ZOOM = 2.0
# Tilt and size are held too when that asks for at most this much more zoom than holding the position alone.
LOCK_TURN_COST = 1.12
# How far the result may show past an edge of the picture that the subject itself crosses, as a share of that side.
LOCK_OVER = 0.04
# How well a frame must match the subject (correlation, 1 = the same): no other place worth trying (a near miss a few
# pixels off still scores about 0.9), sure enough to compare others with, too weak for this view, not found.
LOCK_EXACT, LOCK_SURE, LOCK_WEAK, LOCK_LOST = 0.95, 0.85, 0.7, 0.6
# Share of frames that may miss the subject (something passing in front); they take the path between their neighbours.
LOCK_MAX_MISSED = 0.3


class View:
    """The subject as one frame shows it. A pose (x, y, scale, angle) says where the box is in a frame."""

    def __init__(self, frame, pose, w, h):
        import cv2
        import numpy as np
        self.k = min(1.0, 160.0 / max(w, h))
        nw, nh = max(12, round(w * self.k)), max(12, round(h * self.k))
        x, y = np.meshgrid((np.arange(nw) - (nw - 1) / 2) / self.k, (np.arange(nh) - (nh - 1) / 2) / self.k)
        self.x, self.y = x.astype(np.float32), y.astype(np.float32)
        self.picture, seen = self.sample(frame, pose)
        # The middle of the box counts most: its corners are usually background.
        self.window = np.exp(-2 * ((x / (w / 2)) ** 2 + (y / (h / 2)) ** 2) ** 2).astype(np.float32) * seen
        gx = cv2.Sobel(self.picture, cv2.CV_32F, 1, 0, ksize=3) / 8 * self.k
        gy = cv2.Sobel(self.picture, cv2.CV_32F, 0, 1, ksize=3) / 8 * self.k
        # Columns: shift x, shift y, growth, turn, then contrast and brightness.
        self.slopes = np.stack([gx, gy, gx * x + gy * y, gy * x - gx * y, self.picture, np.ones_like(self.picture)], -1).reshape(-1, 6).astype(np.float64)

    def sample(self, frame, pose):
        import cv2
        import numpy as np
        px, py, scale, angle = pose
        c, s = scale * np.cos(angle), scale * np.sin(angle)
        mx = (c * self.x - s * self.y + px).astype(np.float32)
        my = (s * self.x + c * self.y + py).astype(np.float32)
        h, w = frame.shape
        part = cv2.remap(frame, mx, my, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE).astype(np.float32)
        inside = (mx >= 0) & (my >= 0) & (mx <= w - 1) & (my <= h - 1)
        return cv2.GaussianBlur(part, (0, 0), 1.0), inside.astype(np.float32)

    def contrast(self):
        import numpy as np
        w = self.window / max(float(self.window.sum()), 1e-6)
        return float(np.sqrt((w * (self.picture - (w * self.picture).sum()) ** 2).sum()))

    def align(self, frame, pose):
        """[pose] refined to a fraction of a pixel (inverse compositional Gauss-Newton with Tukey weights, so what
        moves differently from the subject inside the box is ignored), and how well it matches, -1 for not at all."""
        import numpy as np
        p = np.array(pose, dtype=np.float64)
        t = self.picture.ravel()
        for _ in range(30):
            now, seen = self.sample(frame, p)
            w = (self.window * seen).ravel()
            if w.sum() < 0.25 * self.window.sum():
                return p, -1.0
            share = w / w.sum()
            q = now.ravel()
            mt, mq = (share * t).sum(), (share * q).sum()
            gain = max(np.sqrt((share * (q - mq) ** 2).sum()), 1e-3) / max(np.sqrt((share * (t - mt) ** 2).sum()), 1e-3)
            r = (q - mq) / gain + mt - t
            spread = 1.4826 * np.median(np.abs(r[w > 0.1])) + 1.0 if (w > 0.1).any() else 1.0
            weighted = self.slopes * (w * (1 - np.clip(r / (4.685 * spread), -1, 1) ** 2) ** 2)[:, None]
            d = np.linalg.lstsq(self.slopes.T @ weighted, weighted.T @ r, rcond=None)[0]
            # The step was measured on the subject's own picture: undo it there, then place that in the frame.
            size, turn = 1 / max(np.hypot(1 + d[2], d[3]), 1e-3), -np.arctan2(d[3], 1 + d[2])
            ex = -(np.cos(turn) * d[0] - np.sin(turn) * d[1]) * size
            ey = -(np.sin(turn) * d[0] + np.cos(turn) * d[1]) * size
            c, s = p[2] * np.cos(p[3]), p[2] * np.sin(p[3])
            p = np.array([p[0] + c * ex - s * ey, p[1] + s * ex + c * ey, p[2] * size, p[3] + turn])
            if not np.isfinite(p).all() or not 0.5 < p[2] / pose[2] < 2 or abs(p[3] - pose[3]) > 0.8:
                return np.array(pose, dtype=np.float64), -1.0
            if abs(d[0]) + abs(d[1]) + (abs(d[2]) + abs(d[3])) * 40 < 0.01:
                break
        now, seen = self.sample(frame, p)
        w = self.window * seen
        w = w / max(float(w.sum()), 1e-6)
        a, b = self.picture - (w * self.picture).sum(), now - (w * now).sum()
        return p, float((w * a * b).sum() / np.sqrt((w * a * a).sum() * (w * b * b).sum() + 1e-6))

    def search(self, frame, pose, reach):
        """The place within [reach] pixels of [pose] that looks most like the subject, to a few pixels."""
        import cv2
        import numpy as np
        k = self.k / 2
        small = cv2.resize(frame, None, fx=k, fy=k, interpolation=cv2.INTER_AREA)
        look = np.clip(cv2.resize(self.picture, None, fx=0.5, fy=0.5, interpolation=cv2.INTER_AREA), 0, 255).astype(np.uint8)
        th, tw = look.shape
        h, w = small.shape
        r = int(reach * k) + 2
        # The box may hang over the edge of the frame by half its size.
        x0, x1 = max(-tw // 2, int(pose[0] * k - tw / 2) - r), min(w - tw // 2, int(pose[0] * k - tw / 2) + r)
        y0, y1 = max(-th // 2, int(pose[1] * k - th / 2) - r), min(h - th // 2, int(pose[1] * k - th / 2) + r)
        if x1 <= x0 or y1 <= y0:
            return pose
        wide = cv2.copyMakeBorder(small, th, th, tw, tw, cv2.BORDER_REPLICATE)
        score = cv2.matchTemplate(wide[y0 + th:y1 + 2 * th, x0 + tw:x1 + 2 * tw], look, cv2.TM_CCOEFF_NORMED)
        _, _, _, at = cv2.minMaxLoc(score)
        return ((x0 + at[0] + tw / 2) / k, (y0 + at[1] + th / 2) / k, pose[2], pose[3])


def follow(video, order, first, pose, w, h, tick):
    """Where the subject is in each frame of [order], starting from [pose]: {frame: pose}, frames that miss it left out.
    Every frame is compared with the picked one, so nothing drifts; when the subject has turned too far from it, the
    last sure frame becomes a second view to compare with."""
    long_side = max(video.shape[1:])
    views = [first]
    sure = None
    missed = 0
    found = {}
    for i in order:
        frame = video[i]
        reach = 0.12 * long_side * (1 + missed / 3)

        def best(options):
            result = (pose, -1.0)
            for view in options:
                got = view.align(frame, pose)
                if got[1] < LOCK_EXACT:
                    got = max(got, view.align(frame, view.search(frame, pose, reach)), key=lambda g: g[1])
                result = max(result, got, key=lambda g: g[1])
                if result[1] >= LOCK_SURE:
                    break
            return result

        now, match = best(views)
        if match < LOCK_WEAK and sure is not None:
            views = [first, View(video[sure[0]], sure[1], w, h)]
            sure = None
            now, match = max((now, match), best(views[1:]), key=lambda g: g[1])
        if match >= LOCK_LOST:
            pose = tuple(now)
            found[i] = pose
            missed = 0
            if match >= LOCK_SURE:
                sure = (i, pose)
        else:
            missed += 1
        tick()
    return found


def least_zoom(path, width, height):
    """The smallest zoom at which a frame that follows [path] (x, y, scale, angle per frame) never shows past the
    picture's edges, and where its centre sits from the subject. The share of the picture that fits is a concave
    function of that place, so a shrinking grid finds its top."""
    import numpy as np
    c, s = path[:, 2] * np.cos(path[:, 3]), path[:, 2] * np.sin(path[:, 3])
    half_w = (np.abs(c) * width + np.abs(s) * height) / 2
    half_h = (np.abs(s) * width + np.abs(c) * height) / 2
    centre = np.array([width / 2 - path[:, 0].mean(), height / 2 - path[:, 1].mean()])
    span = np.array([width / 2, height / 2])
    grid = np.linspace(-1, 1, 21)
    top = -1.0

    def share(places):
        x = path[:, 0] + places[:, :1] * c - places[:, 1:] * s
        y = path[:, 1] + places[:, :1] * s + places[:, 1:] * c
        return np.minimum(np.minimum(x, width - x) / half_w, np.minimum(y, height - y) / half_h).min(axis=1)

    for _ in range(30):
        places = np.stack(np.meshgrid(grid * span[0], grid * span[1]), -1).reshape(-1, 2) + centre
        fits = share(places)
        top = float(fits.max())
        centre = places[fits.argmax()]
        span = span * 0.6
    top = min(1.0, top) * 0.9995
    if top < 1e-3:
        return float("inf"), centre
    # One direction usually has room to spare: use it to leave the subject where the shot had it.
    wanted = np.array([width / 2 - path[:, 0].mean(), height / 2 - path[:, 1].mean()]) * top
    for way in ((1, 1), (1, 0), (0, 1)):
        near, far = 0.0, 1.0
        for _ in range(20):
            step = far if near == 0 and far == 1 else (near + far) / 2
            if share((centre + (wanted - centre) * way * step)[None])[0] >= top:
                near = step
            else:
                far = step
            if near == 1:
                break
        centre = centre + (wanted - centre) * way * near
    return 1 / top, centre


def reach(poses, box):
    """Half the width and height a subject of size [box] takes in each frame. It counts as the ellipse in its box: when it
    tilts, the corners that swing out are background."""
    import numpy as np
    c, s = np.cos(poses[:, 3]), np.sin(poses[:, 3])
    return np.stack([np.hypot(box[0] * c, box[1] * s), np.hypot(box[0] * s, box[1] * c)], 1) / 2 * poses[:, 2:3]


def bounds(path, poses, box):
    """The part of the result's plane the subject takes over the whole clip, from the point that [path] holds:
    (left, top), (right, bottom)."""
    import numpy as np
    dx, dy = (poses[:, :2] - path[:, :2]).T
    c, s = np.cos(path[:, 3]) / path[:, 2], np.sin(path[:, 3]) / path[:, 2]
    at = np.stack([c * dx + s * dy, c * dy - s * dx], 1)
    half = reach(np.stack([dx, dy, poses[:, 2] / path[:, 2], poses[:, 3] - path[:, 3]], 1), box)
    return (at - half).min(axis=0), (at + half).max(axis=0)


def whole_zoom(path, width, height, subject, over):
    """Like least_zoom, with the [subject] (its bounds) whole in the result, which may show past the picture's left, top,
    right and bottom by [over] pixels; an infinite zoom when there is no such place. Every limit is linear in the centre
    and in 1 / zoom, so this is a small linear program: solve it for a few limits, add the one that breaks most, repeat."""
    from itertools import combinations

    import numpy as np
    c, s = path[:, 2] * np.cos(path[:, 3]), path[:, 2] * np.sin(path[:, 3])
    half_w = (np.abs(c) + np.abs(s) * height / width) / 2
    half_h = (np.abs(s) + np.abs(c) * height / width) / 2
    (left, top), (right, bottom) = subject
    tall = height / width
    # rows @ (centre x, centre y, width / zoom) <= limits; the first ones alone already bound the answer.
    rows = np.concatenate([
        [[0, 0, 1], [0, 0, -1], [1, 0, -0.5], [-1, 0, -0.5], [0, 1, -tall / 2], [0, -1, -tall / 2]],
        np.stack([-c, s, half_w], 1), np.stack([c, -s, half_w], 1), np.stack([-s, -c, half_h], 1), np.stack([s, c, half_h], 1)])
    limits = np.concatenate([
        [width, 0, left, -right, top, -bottom],
        path[:, 0] + over[0], width - path[:, 0] + over[2], path[:, 1] + over[1], height - path[:, 1] + over[3]])
    used = list(range(6))
    while True:
        corners = np.array(list(combinations(used, 3)))
        corners = corners[np.abs(np.linalg.det(rows[corners])) > 1e-9]
        found = np.linalg.solve(rows[corners], limits[corners][..., None])[..., 0]
        found = found[(found @ rows[used].T <= limits[used] + 1e-6).all(axis=1)]
        if len(found) == 0:
            return float("inf"), np.zeros(2)
        best = found[found[:, 2].argmax()]
        broken = rows @ best - limits
        if broken.max() <= 1e-5:
            break
        used.append(int(broken.argmax()))
    if best[2] < 1e-3 * width:
        return float("inf"), np.zeros(2)
    centre, size = best[:2], best[2]
    # The room to spare leaves the subject where the shot had it.
    wanted = (np.array([width, height]) / 2 - path[:, :2].mean(axis=0)) * size / width
    for way in ((1, 1), (1, 0), (0, 1)):
        step = (wanted - centre) * way
        slope = rows[:, :2] @ step
        room = limits + 1e-5 - rows @ np.append(centre, size)
        far = slope > 1e-9
        centre = centre + step * min(1.0, float((room[far] / slope[far]).min(initial=1.0)))
    return width / size, centre


def camera_path(poses, fps, width, height, box):
    """How the frame has to move so the subject, [box] pixels wide and high, stays put: (path, zoom, centre, held).
    Position, tilt and size when it costs little zoom, else the position; a subject that wanders too far keeps its slow
    movement, without the shake. The subject stays whole when it can, with the least zoom that does it."""
    import cv2
    import numpy as np
    still = poses.copy()
    still[:, 2:] = (1.0, 0.0)

    def hold(least):
        zoom, centre = least(still)
        full_zoom, full_centre = least(poses)
        if full_zoom <= min(LOCK_MAX_ZOOM, zoom * LOCK_TURN_COST):
            return poses, full_zoom, full_centre, True
        return (still, zoom, centre, True) if zoom <= LOCK_MAX_ZOOM else None

    def ease(least):
        slow = cv2.GaussianBlur(poses[:, :2], (1, 0), sigmaX=0.01, sigmaY=fps, borderType=cv2.BORDER_REPLICATE)
        for share in np.linspace(0.95, 0, 20):
            eased = still.copy()
            eased[:, :2] = poses[:, :2] - slow + slow * share + slow.mean(axis=0) * (1 - share)
            zoom, centre = least(eased)
            if zoom <= LOCK_MAX_ZOOM:
                return eased, zoom, centre, False
        return None

    def edges(path):
        return least_zoom(path, width, height)

    plain = hold(edges) or ease(edges)
    if plain is not None:
        path, zoom, centre, _ = plain
        view = np.array([width, height]) / 2 / zoom
        low, high = bounds(path, poses, box)
        if (low >= centre - view - 0.5).all() and (high <= centre + view + 0.5).all():
            return plain

    size = np.array([width, height])
    half = reach(poses, box)
    crossed = np.concatenate([(poses[:, :2] - half).min(axis=0) <= 0, (poses[:, :2] + half).max(axis=0) >= size])

    def whole(over):
        return lambda path: whole_zoom(path, width, height, bounds(path, poses, box), over)

    inside, past = whole(np.zeros(4)), whole(crossed * LOCK_OVER * np.tile(size, 2))
    plan = hold(inside) or hold(past)
    if plan is None and (plain is None or not plain[3]):
        plan = ease(inside) or ease(past)
    return plan or plain


def cmd_lock(args):
    import os

    import cv2
    import numpy as np
    w, h = args.width, args.height
    fps = eval_rate(args.fps)
    k = min(1.0, LOCK_TRACK_SIDE / max(w, h))
    tw, th = max(2, round(w * k)), max(2, round(h * k))
    cut = [args.ffmpeg, "-v", "error", "-ss", f"{args.start:.6f}", "-t", f"{args.end - args.start:.6f}", "-i", args.video, "-an", "-vf"]
    # The small copy sits in a file: a minute of video would not fit in memory.
    small = os.path.join(args.work, "lock.gray")
    subprocess.run([*cut, f"fps={args.fps},scale={tw}:{th}:flags=area,format=gray", "-f", "rawvideo", "-y", small], check=True)
    n = os.path.getsize(small) // (tw * th)
    if n == 0:
        raise SystemExit("No picture found in this clip")
    progress(0.1)
    video = np.memmap(small, dtype=np.uint8, mode="r", shape=(n, th, tw))
    ref = max(0, min(n - 1, round(args.at * fps)))
    left, top, right, bottom = args.box
    bw, bh = (right - left) * tw, (bottom - top) * th
    pose = ((left + right) / 2 * tw - 0.5, (top + bottom) / 2 * th - 0.5, 1.0, 0.0)
    first = View(video[ref], pose, bw, bh)
    if first.contrast() < 4:
        return emit({"error": "plain"})
    done = [0]

    def tick():
        done[0] += 1
        if done[0] % 5 == 0:
            progress(0.1 + 0.45 * done[0] / (n + 1))

    found = follow(video, range(ref, n), first, pose, bw, bh, tick)
    found.update(follow(video, range(ref - 1, -1, -1), first, pose, bw, bh, tick))
    if len(found) < (1 - LOCK_MAX_MISSED) * n:
        return emit({"error": "lost", "found": len(found) / n})
    seen = sorted(found)
    track = np.array([found[i] for i in seen])
    poses = np.stack([np.interp(np.arange(n), seen, track[:, j]) for j in range(4)], 1)
    # From pixels of the small copy to the full picture's, measured from its corner.
    poses[:, 0] = (poses[:, 0] + 0.5) * w / tw
    poses[:, 1] = (poses[:, 1] + 0.5) * h / th
    plan = camera_path(poses, fps, w, h, ((right - left) * w, (bottom - top) * h))
    if plan is None:
        return emit({"error": "far"})
    path, zoom, centre, held = plan

    # The planes are moved as they are, never through RGB, so the colours stay the source's.
    size = w * h * 3 // 2
    decode = [*cut, f"fps={args.fps},scale={w}:{h}:out_range=tv,format=yuv420p", "-f", "rawvideo", "-"]
    encode = [args.ffmpeg, "-y", "-v", "error", "-f", "rawvideo", "-pix_fmt", "yuv420p", "-s", f"{w}x{h}", "-r", args.fps, "-i", "-", *args.encoder]
    with subprocess.Popen(decode, stdout=subprocess.PIPE) as src, subprocess.Popen(encode, stdin=subprocess.PIPE) as out:
        for i in range(n):
            buf = src.stdout.read(size)
            if len(buf) < size:
                break
            planes = np.frombuffer(buf, dtype=np.uint8)
            x, y, scale, angle = path[i]
            turn = scale * np.array([[np.cos(angle), -np.sin(angle)], [np.sin(angle), np.cos(angle)]])
            corner = np.array([x, y]) + turn @ (centre - np.array([w, h]) / 2 / zoom)
            at = 0
            for pw, ph in ((w, h), (w // 2, h // 2), (w // 2, h // 2)):
                m = turn / zoom
                shift = corner * (pw / w) + m @ np.array([0.5, 0.5]) - 0.5
                plane = planes[at:at + pw * ph].reshape(ph, pw)
                at += pw * ph
                # Past the edge the last line is repeated: a mirrored strip would show a second piece of the subject.
                moved = cv2.warpAffine(plane, np.hstack([m, shift[:, None]]), (pw, ph), flags=cv2.INTER_CUBIC | cv2.WARP_INVERSE_MAP, borderMode=cv2.BORDER_REPLICATE)
                out.stdin.write(moved.tobytes())
            if i % 5 == 0:
                progress(0.55 + 0.45 * i / n)
        out.stdin.close()
        if out.wait() != 0:
            raise SystemExit("ffmpeg could not write the result")
        if src.wait() != 0:
            raise SystemExit("ffmpeg could not read the video")
    emit({"frames": n, "found": len(found) / n, "zoom": round(zoom, 3), "held": held})


def eval_rate(text):
    if "/" in text:
        a, b = text.split("/", 1)
        return float(a) / float(b) if float(b) else 30.0
    return float(text)


def main():
    parser = argparse.ArgumentParser(prog="clapchat_ai")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("check")
    t = sub.add_parser("transcribe")
    t.add_argument("--audio", nargs="+", required=True)
    t.add_argument("--model", default="small")
    t.add_argument("--device", default="cpu")
    t.add_argument("--compute-type", default="int8")
    t.add_argument("--model-dir")
    t.add_argument("--language")
    t.add_argument("--threads", type=int, default=0)
    t.add_argument("--fillers", action="store_true")
    k = sub.add_parser("track")
    k.add_argument("--video", required=True)
    k.add_argument("--start", type=float, required=True)
    k.add_argument("--end", type=float, required=True)
    k.add_argument("--width", type=int, required=True, help="display width of the source, or of its crop")
    k.add_argument("--height", type=int, required=True, help="display height of the source, or of its crop")
    k.add_argument("--crop", type=float, nargs=4, metavar=("LEFT", "TOP", "RIGHT", "BOTTOM"), help="the part of the picture used, in fractions")
    k.add_argument("--axis", choices=["x", "y"], default="x", help="the way the view can move")
    k.add_argument("--window", type=float, required=True, help="share of the picture the view shows along the axis")
    k.add_argument("--fps", type=float, default=8.0)
    k.add_argument("--model")
    k.add_argument("--model-dir")
    k.add_argument("--threads", type=int, default=0)
    k.add_argument("--ffmpeg", default="ffmpeg")
    m = sub.add_parser("matte")
    m.add_argument("--video", required=True)
    m.add_argument("--start", type=float, required=True)
    m.add_argument("--end", type=float, required=True)
    m.add_argument("--width", type=int, required=True, help="width of the result, even")
    m.add_argument("--height", type=int, required=True, help="height of the result, even")
    m.add_argument("--fps", required=True, help="frame rate as ffmpeg writes it, e.g. 30000/1001")
    m.add_argument("--backdrop", choices=["clear", "blur", "color"], required=True)
    m.add_argument("--color", default="#000000")
    m.add_argument("--model")
    m.add_argument("--model-dir")
    m.add_argument("--device", default="auto")
    m.add_argument("--threads", type=int, default=0)
    m.add_argument("--ffmpeg", default="ffmpeg")
    m.add_argument("encoder", nargs=argparse.REMAINDER, help="after --: ffmpeg output arguments for the result")
    s = sub.add_parser("lock")
    s.add_argument("--video", required=True)
    s.add_argument("--start", type=float, required=True)
    s.add_argument("--end", type=float, required=True)
    s.add_argument("--at", type=float, required=True, help="when the subject is in the box, in seconds from the start")
    s.add_argument("--box", type=float, nargs=4, required=True, metavar=("LEFT", "TOP", "RIGHT", "BOTTOM"), help="the subject, in fractions of the picture")
    s.add_argument("--width", type=int, required=True, help="width of the result, even")
    s.add_argument("--height", type=int, required=True, help="height of the result, even")
    s.add_argument("--fps", required=True, help="frame rate as ffmpeg writes it, e.g. 30000/1001")
    s.add_argument("--work", required=True, help="folder for a temporary copy of the frames")
    s.add_argument("--ffmpeg", default="ffmpeg")
    s.add_argument("encoder", nargs=argparse.REMAINDER, help="after --: ffmpeg output arguments for the result")
    args = parser.parse_args()
    if args.cmd in ("matte", "lock"):
        args.encoder = args.encoder[1:] if args.encoder[:1] == ["--"] else args.encoder
    {"check": cmd_check, "transcribe": cmd_transcribe, "track": cmd_track, "matte": cmd_matte, "lock": cmd_lock}[args.cmd](args)


if __name__ == "__main__":
    main()
