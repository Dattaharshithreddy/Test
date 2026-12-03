"""Synthetic burst tests for the Netra engine (desktop).

Builds a noisy hand-shake burst from a clean photo, runs the engine and reports
PSNR of a single noisy frame vs the merged result, plus ghosting and bokeh checks.
"""
import os
import subprocess
import sys

import cv2
import numpy as np
from skimage import data

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = sys.argv[1] if len(sys.argv) > 1 else "/tmp/netra_test"
os.makedirs(OUT, exist_ok=True)
BIN = os.path.join(OUT, "test_engine")
rng = np.random.default_rng(7)


def base_image(w, h):
    imgs = [data.astronaut(), data.coffee(), data.chelsea(), data.rocket()]
    tiles = [cv2.resize(i, (w // 2, h // 2), interpolation=cv2.INTER_AREA) for i in imgs]
    top = np.hstack(tiles[:2])
    bot = np.hstack(tiles[2:])
    return np.vstack([top, bot])


def to_i420(rgb):
    yuv = cv2.cvtColor(rgb, cv2.COLOR_RGB2YUV_I420)
    return yuv.tobytes()


def psnr(a, b):
    mse = np.mean((a.astype(np.float64) - b.astype(np.float64)) ** 2)
    return 10 * np.log10(255 * 255 / mse)


def nv21_to_rgb(buf, w, h):
    arr = np.frombuffer(buf, np.uint8).reshape(h * 3 // 2, w)
    return cv2.cvtColor(arr, cv2.COLOR_YUV2RGB_NV21)


def make_burst(clean, n, sigma, max_shift, mover=None):
    h, w = clean.shape[:2]
    frames = []
    for i in range(n):
        dx, dy = (0, 0) if i == 0 else rng.uniform(-max_shift, max_shift, 2)
        m = np.float32([[1, 0, dx], [0, 1, dy]])
        img = cv2.warpAffine(clean, m, (w, h), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REFLECT)
        if mover is not None:
            x = 200 + i * mover
            cv2.circle(img, (int(x), h // 2), 60, (230, 40, 40), -1)
        lin = img.astype(np.float32)
        noisy = lin + rng.normal(0, 1, lin.shape) * sigma * (0.4 + 0.6 * np.sqrt(lin / 255.0 + 0.02))
        frames.append(np.clip(noisy, 0, 255).astype(np.uint8))
    return frames


def run(frames, name, args=()):
    h, w = frames[0].shape[:2]
    path = os.path.join(OUT, name + ".bin")
    with open(path, "wb") as f:
        f.write(np.int32([w, h, len(frames)]).tobytes())
        for fr in frames:
            f.write(to_i420(fr))
    outp = os.path.join(OUT, name + ".nv21")
    r = subprocess.run([BIN, path, outp, *args], capture_output=True, text=True)
    if r.returncode != 0:
        raise SystemExit(f"engine failed ({r.returncode}): {r.stderr}")
    print("   ", r.stdout.strip())
    os.remove(path)
    return nv21_to_rgb(open(outp, "rb").read(), w, h)


NEUTRAL = ["gain=1", "shadows=0", "contrast=0", "sat=1", "sharpen=0"]


def main():
    subprocess.check_call(["g++", "-O3", "-std=c++17", "-pthread", "-o", BIN,
                           os.path.join(HERE, "test_engine.cpp"),
                           os.path.join(HERE, "../app/src/main/cpp/engine.cpp")])
    w, h = 2048, 1536
    clean = base_image(w, h)
    ok = True
    for sigma, n, shift in [(6, 6, 6), (14, 8, 14), (25, 12, 30)]:
        print(f"burst: noise {sigma}, {n} frames, shake +-{shift}px")
        frames = make_burst(clean, n, sigma, shift)
        ref = cv2.cvtColor(cv2.cvtColor(clean, cv2.COLOR_RGB2YUV_I420), cv2.COLOR_YUV2RGB_I420)
        single = run(frames[:1], "single", NEUTRAL + ["nr=0", "chroma=0"])
        merged = run(frames, "merged", NEUTRAL + ["nr=0.5", "chroma=1"])
        # best frame may not be frame 0: compare against the best-matching shift is overkill,
        # frame 0 is unshifted and equally sharp, so the engine may pick another one. Report both.
        p1, p2 = psnr(single, ref), psnr(merged, ref)
        print(f"    PSNR single {p1:.2f} dB -> merged {p2:.2f} dB")
        cv2.imwrite(os.path.join(OUT, f"n{sigma}_single.png"), cv2.cvtColor(single, cv2.COLOR_RGB2BGR)[400:1000, 300:1100])
        cv2.imwrite(os.path.join(OUT, f"n{sigma}_merged.png"), cv2.cvtColor(merged, cv2.COLOR_RGB2BGR)[400:1000, 300:1100])

    print("moving object (ghost test)")
    frames = make_burst(clean, 8, 10, 8, mover=45)
    merged = run(frames, "ghost", NEUTRAL + ["nr=0.5"])
    cv2.imwrite(os.path.join(OUT, "ghost.png"), cv2.cvtColor(merged, cv2.COLOR_RGB2BGR)[h // 2 - 200:h // 2 + 200, 0:1000])

    print("full look (photo preset) + bokeh")
    frames = make_burst(clean, 6, 8, 8)
    look = run(frames, "look", ["gain=1.5", "shadows=0.3", "contrast=0.15", "sat=1.08", "sharpen=0.7"])
    cv2.imwrite(os.path.join(OUT, "look.jpg"), cv2.cvtColor(look, cv2.COLOR_RGB2BGR))
    mask = np.zeros((h // 4, w // 4), np.float32)
    cv2.ellipse(mask, (w // 16 + 10, h // 8), (90, 150), 0, 0, 360, 1.0, -1)
    mp = os.path.join(OUT, "mask.bin")
    with open(mp, "wb") as f:
        f.write(np.int32([mask.shape[1], mask.shape[0]]).tobytes())
        f.write(mask.tobytes())
    bok = run(frames, "bokeh", [mp, "0.012", "gain=1.5"])
    cv2.imwrite(os.path.join(OUT, "bokeh.jpg"), cv2.cvtColor(bok, cv2.COLOR_RGB2BGR))
    return ok


if __name__ == "__main__":
    main()
