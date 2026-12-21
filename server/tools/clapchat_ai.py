#!/usr/bin/env python3
"""Clapchat AI helper: speech to text and subject tracking for the companion server.

Subcommands print one JSON document on stdout; progress goes to stderr as "PROGRESS <0..1>" lines.

  check                    which features work with the installed packages
  transcribe --audio F...  word timestamps with faster-whisper (16 kHz mono 16-bit WAV input)
  track --video F ...      horizontal position of the main subject over time, with OpenCV
  matte --video F ... -- ENCODER ARGS
                           the person cut out of each frame with Robust Video Matting (ONNX), composited over a
                           transparent, blurred or coloured background and piped into ffmpeg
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
        import os

        import cv2
        import numpy
        cascade = os.path.join(cv2.data.haarcascades, "haarcascade_frontalface_default.xml")
        if not os.path.exists(cascade) or not hasattr(cv2, "HOGDescriptor"):
            raise RuntimeError(f"OpenCV {cv2.__version__} lacks the face/person detectors (use opencv 4.x)")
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


# --- track ------------------------------------------------------------------------------------

def frames(args, width, height):
    """Frames of the window, [args.fps] per second, as BGR arrays width x height, decoded by ffmpeg."""
    import numpy as np
    cmd = [args.ffmpeg, "-v", "error", "-ss", f"{args.start:.3f}", "-t", f"{args.end - args.start:.3f}", "-i", args.video,
           "-an", "-vf", f"fps={args.fps},scale={width}:{height}", "-f", "rawvideo", "-pix_fmt", "bgr24", "-"]
    size = width * height * 3
    with subprocess.Popen(cmd, stdout=subprocess.PIPE) as p:
        while True:
            buf = p.stdout.read(size)
            if len(buf) < size:
                break
            yield np.frombuffer(buf, dtype=np.uint8).reshape(height, width, 3)
        if p.wait() != 0:
            raise SystemExit("ffmpeg could not read the video")


def spectral_residual(gray):
    """Where the eye goes in a still frame (Hou & Zhang 2007): centroid of the saliency map, or None."""
    import cv2
    import numpy as np
    small = cv2.resize(gray, (64, 64), interpolation=cv2.INTER_AREA).astype(np.float32)
    f = np.fft.fft2(small)
    log_amp = np.log(np.abs(f) + 1e-6)
    residual = log_amp - cv2.blur(log_amp, (3, 3))
    sal = np.abs(np.fft.ifft2(np.exp(residual + 1j * np.angle(f)))) ** 2
    sal = cv2.GaussianBlur(sal.astype(np.float32), (9, 9), 2.5)
    top = sal >= np.percentile(sal, 95)
    weights = (sal * top).sum(axis=0)
    if weights.sum() <= 0:
        return None
    return float((weights * (np.arange(64) + 0.5)).sum() / weights.sum() / 64)


def cmd_track(args):
    import os

    import cv2
    import numpy as np

    width = 480
    height = max(2, int(round(width * args.height / args.width / 2)) * 2)
    faces = cv2.CascadeClassifier(os.path.join(cv2.data.haarcascades, "haarcascade_frontalface_default.xml"))
    profiles = cv2.CascadeClassifier(os.path.join(cv2.data.haarcascades, "haarcascade_profileface.xml"))
    hog = cv2.HOGDescriptor()
    hog.setSVMDetector(cv2.HOGDescriptor_getDefaultPeopleDetector())
    motion = cv2.createBackgroundSubtractorMOG2(history=12, varThreshold=32, detectShadows=False)

    expected = max(1, int((args.end - args.start) * args.fps))
    found = {"face": [], "person": [], "motion": [], "saliency": []}
    last = {"face": None, "person": None}
    n = 0
    for i, frame in enumerate(frames(args, width, height)):
        n = i + 1
        gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
        eq = cv2.equalizeHist(gray)
        min_face = max(16, height // 14)

        # Several faces: the biggest wins, with a bonus for staying near the last one.
        boxes = list(faces.detectMultiScale(eq, 1.1, 5, minSize=(min_face, min_face)))
        if not boxes:
            boxes = list(profiles.detectMultiScale(eq, 1.1, 5, minSize=(min_face, min_face)))
            boxes += [(width - x - w, y, w, h) for (x, y, w, h) in profiles.detectMultiScale(cv2.flip(eq, 1), 1.1, 5, minSize=(min_face, min_face))]
        found["face"].append(best(boxes, width, last, "face"))

        people, weights = hog.detectMultiScale(gray, winStride=(8, 8), padding=(8, 8), scale=1.05)
        people = [b for b, wt in zip(people, np.ravel(weights) if len(people) else []) if wt > 0.5]
        found["person"].append(best(people, width, last, "person"))

        mask = motion.apply(cv2.GaussianBlur(gray, (5, 5), 0))
        moving = mask > 0
        share = moving.mean()
        if i >= 2 and 0.001 < share < 0.4:
            cols = moving.sum(axis=0).astype(np.float64)
            found["motion"].append(float((cols * (np.arange(width) + 0.5)).sum() / cols.sum() / width))
        else:
            found["motion"].append(None)

        found["saliency"].append(spectral_residual(gray))
        progress(min(0.99, n / expected))

    # One method for the whole clip, so the frame does not jump between what different detectors see.
    method = "center"
    for m in ("face", "person", "motion", "saliency"):
        hits = sum(1 for u in found[m] if u is not None)
        if n and hits / n >= (0.25 if m in ("face", "person") else 0.4):
            method = m
            break
    samples = [{"t": round(i / args.fps, 3), "u": (None if method == "center" else found[method][i])} for i in range(n)]
    progress(1.0)
    emit({"method": method, "fps": args.fps, "samples": samples})


def best(boxes, width, last, key):
    if len(boxes) == 0:
        return None
    prev = last[key]

    def score(b):
        x, _, w, h = b
        u = (x + w / 2) / width
        return w * h * (1.0 - (0.5 * abs(u - prev) if prev is not None else 0.0))

    x, _, w, _ = max(boxes, key=score)
    last[key] = (x + w / 2) / width
    return float(last[key])


# --- matte ------------------------------------------------------------------------------------

# Robust Video Matting (Lin et al. 2021), MobileNetV3 variant: GPL-3.0, https://github.com/PeterL1n/RobustVideoMatting
RVM_URL = "https://github.com/PeterL1n/RobustVideoMatting/releases/download/v1.0.0/rvm_mobilenetv3_fp32.onnx"
RVM_SHA256 = "88d4531297118f595bf2fd60f6f566aec2e559393802d1f436c380f0cbbd2828"


def rvm_model(path, model_dir):
    """The model file: the configured one, or the release file downloaded once into model_dir and checked."""
    import hashlib
    import os
    import urllib.request
    if path:
        return path
    folder = os.path.join(model_dir or os.path.join(os.path.expanduser("~"), ".cache", "clapchat"), "rvm")
    target = os.path.join(folder, "rvm_mobilenetv3_fp32.onnx")
    if os.path.exists(target):
        return target
    os.makedirs(folder, exist_ok=True)
    tmp = target + ".part"
    urllib.request.urlretrieve(RVM_URL, tmp)
    with open(tmp, "rb") as f:
        digest = hashlib.sha256(f.read()).hexdigest()
    if digest != RVM_SHA256:
        os.remove(tmp)
        raise SystemExit("The background removal model did not download correctly")
    os.replace(tmp, target)
    return target


def rvm_session(model, device, threads):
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
    session = rvm_session(rvm_model(args.model, args.model_dir), args.device, args.threads)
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
    k.add_argument("--width", type=int, required=True, help="display width of the source")
    k.add_argument("--height", type=int, required=True, help="display height of the source")
    k.add_argument("--fps", type=float, default=4.0)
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
    args = parser.parse_args()
    if args.cmd == "matte":
        args.encoder = args.encoder[1:] if args.encoder[:1] == ["--"] else args.encoder
    {"check": cmd_check, "transcribe": cmd_transcribe, "track": cmd_track, "matte": cmd_matte}[args.cmd](args)


if __name__ == "__main__":
    main()
