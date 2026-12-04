"""Realistic-noise test: spatially correlated luma grain and blotchy chroma noise,
like a phone sensor after demosaic with the camera's noise reduction switched off."""
import os, sys, subprocess
import numpy as np, cv2
sys.argv = [sys.argv[0], "/tmp/netra_test"] + sys.argv[1:]
import test_engine as t

rng = np.random.default_rng(3)
OUT = "/tmp/grain"

def corr_noise(shape, sigma, blur):
    n = rng.normal(0, 1, shape).astype(np.float32)
    n = cv2.GaussianBlur(n, (0, 0), blur)
    return n / n.std() * sigma

def burst(clean, n, sigma, shift):
    h, w = clean.shape[:2]
    frames = []
    global SHIFTS
    SHIFTS = []
    for i in range(n):
        dx, dy = (0, 0) if i == 0 else rng.uniform(-shift, shift, 2)
        m = np.float32([[1, 0, dx], [0, 1, dy]])
        SHIFTS.append(m)
        img = cv2.warpAffine(clean, m, (w, h), flags=cv2.INTER_CUBIC, borderMode=cv2.BORDER_REFLECT).astype(np.float32)
        yuv = cv2.cvtColor(img / 255.0, cv2.COLOR_RGB2YUV) * 255.0
        lum = yuv[..., 0]
        amp = 0.45 + 0.55 * np.sqrt(lum / 255.0 + 0.02)
        yuv[..., 0] += corr_noise(lum.shape, sigma, 0.75) * amp
        yuv[..., 1] += corr_noise(lum.shape, sigma * 0.9, 2.2) * amp
        yuv[..., 2] += corr_noise(lum.shape, sigma * 0.9, 2.2) * amp
        rgb = cv2.cvtColor(yuv / 255.0, cv2.COLOR_YUV2RGB) * 255.0
        frames.append(np.clip(rgb, 0, 255).astype(np.uint8))
    return frames

def main():
    subprocess.check_call(["g++", "-O3", "-std=c++17", "-pthread", "-o", t.BIN,
                           os.path.join(t.HERE, "test_engine.cpp"),
                           os.path.join(t.HERE, "../app/src/main/cpp/engine.cpp")])
    w, h = 2048, 1536
    clean = t.base_image(w, h)
    ref = cv2.cvtColor(cv2.cvtColor(clean, cv2.COLOR_RGB2YUV_I420), cv2.COLOR_YUV2RGB_I420)
    neutral = ["gain=1", "shadows=0", "contrast=0", "sat=1", "sharpen=0"]
    for sigma, n, shift in [(5, 6, 6), (10, 6, 10), (18, 12, 20)]:
        print(f"noise {sigma}, {n} frames")
        fr = burst(clean, n, sigma, shift)
        single = t.run(fr[:1], "g_single", neutral + ["nr=0", "chroma=0"])
        merged = t.run(fr, "g_merged", neutral + ["nr=0.5", "chroma=1"])
        look = t.run(fr, "g_look", ["gain=1", "shadows=0.3", "contrast=0.1", "sat=1.08", "sharpen=0.7", "nr=0.5", "chroma=1"])
        def best(img):
            b = 0
            for m in SHIFTS:
                r = cv2.warpAffine(ref, m, (w, h), flags=cv2.INTER_CUBIC, borderMode=cv2.BORDER_REFLECT)
                b = max(b, t.psnr(img[40:-40, 40:-40], r[40:-40, 40:-40]))
            return b
        print(f"    PSNR single {best(single):.2f} -> merged+nr {best(merged):.2f}")
        c = (slice(380, 780), slice(330, 730))
        row = np.hstack([single[c], merged[c], look[c], clean[c]])
        cv2.imwrite(f"{OUT}/{sys.argv[2] if len(sys.argv) > 2 else 'base'}_n{sigma}.jpg", cv2.cvtColor(row, cv2.COLOR_RGB2BGR), [cv2.IMWRITE_JPEG_QUALITY, 92])

main()
