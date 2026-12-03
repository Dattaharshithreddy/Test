// Self-contained smoke test for the engine (runs in CI before the APK build).
// Builds a noisy hand-shake burst from a synthetic scene and checks that merging
// really lowers the error against the clean scene, and that the full look + bokeh run.
#include <cmath>
#include <cstdio>
#include <random>
#include <vector>

#include "../app/src/main/cpp/engine.h"

static const int W = 960, H = 720;

static float scene(float x, float y) {
    float v = 128 + 50 * std::sin(x * 0.045f) * std::cos(y * 0.06f) + 30 * std::sin((x + y) * 0.21f);
    if ((((int)std::floor(x / 48.0f)) + ((int)std::floor(y / 48.0f))) % 2 == 0) v += 25;
    float dx = x - 600, dy = y - 300;
    if (dx * dx + dy * dy < 90 * 90) v = 215;
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

static double mseY(const std::vector<uint8_t>& nv21, int sx, int sy) {
    double s = 0;
    long n = 0;
    for (int y = 40; y < H - 40; y++)
        for (int x = 40; x < W - 40; x++) {
            double d = (double)nv21[(size_t)y * W + x] - scene((float)(x + sx), (float)(y + sy));
            s += d * d;
            n++;
        }
    return s / n;
}

int main() {
    std::mt19937 rng(11);
    std::normal_distribution<float> noise(0.f, 10.f);
    std::uniform_int_distribution<int> shift(-9, 9);
    netra::Params neutral;
    neutral.exposureGain = 1;
    neutral.shadows = 0;
    neutral.contrast = 0;
    neutral.saturation = 1;
    neutral.sharpen = 0;
    neutral.lumaNR = 0;
    neutral.chromaPasses = 0;

    auto makeFrame = [&](int sx, int sy, std::vector<uint8_t>& y) {
        y.resize((size_t)W * H);
        for (int r = 0; r < H; r++)
            for (int c = 0; c < W; c++) {
                float v = scene((float)(c + sx), (float)(r + sy)) + noise(rng);
                y[(size_t)r * W + c] = (uint8_t)(v < 0 ? 0 : (v > 255 ? 255 : v));
            }
    };
    std::vector<uint8_t> y, u((size_t)W * H / 4, 128), v((size_t)W * H / 4, 128), out((size_t)W * H * 3 / 2);

    // single frame
    netra::Engine one(W, H);
    makeFrame(0, 0, y);
    one.addFrame(y.data(), W, u.data(), v.data(), W / 2, 1);
    one.process(neutral);
    one.toNV21(out.data());
    double mse1 = mseY(out, 0, 0);

    // burst of 8: all frames are equally sharp, so try every shift to find which one became the reference
    netra::Engine burst(W, H);
    std::vector<std::pair<int, int>> shifts;
    for (int i = 0; i < 8; i++) {
        int sx = i == 0 ? 0 : shift(rng), sy = i == 0 ? 0 : shift(rng);
        shifts.push_back({sx, sy});
        makeFrame(sx, sy, y);
        burst.addFrame(y.data(), W, u.data(), v.data(), W / 2, 1);
    }
    burst.process(neutral);
    burst.toNV21(out.data());
    double mse8 = 1e30;
    for (auto& s : shifts) mse8 = std::min(mse8, mseY(out, s.first, s.second));
    printf("single-frame MSE %.1f, 8-frame merge MSE %.1f (%s)\n", mse1, mse8, burst.info().c_str());
    if (!(mse8 < mse1 * 0.3)) {
        printf("FAIL: merge did not reduce noise enough\n");
        return 1;
    }

    // full look + bokeh must run and stay in range
    netra::Engine look(W, H);
    for (int i = 0; i < 4; i++) {
        makeFrame(i, -i, y);
        look.addFrame(y.data(), W, u.data(), v.data(), W / 2, 1);
    }
    netra::Params p;
    p.exposureGain = 1.5f;
    p.autoBright = 1.0f;
    p.chromaPasses = 2;
    look.process(p);
    std::vector<float> mask((size_t)(W / 4) * (H / 4), 0.f);
    for (int r = 40; r < 140; r++)
        for (int c = 80; c < 160; c++) mask[(size_t)r * (W / 4) + c] = 1.f;
    look.applyBokeh(mask.data(), W / 4, H / 4, 0.012f, 6.f);
    look.toNV21(out.data());
    std::vector<uint32_t> prev((size_t)(W / 4) * (H / 4));
    look.preview(4, prev.data());
    double mean = 0;
    for (size_t i = 0; i < (size_t)W * H; i++) mean += out[i];
    mean /= (double)W * H;
    printf("look mean luma %.1f\n", mean);
    if (!(mean > 30 && mean < 240)) {
        printf("FAIL: look output out of range\n");
        return 1;
    }
    printf("OK\n");
    return 0;
}
