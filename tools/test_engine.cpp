// Desktop test harness for the Netra engine.
// usage: test_engine in.bin out.nv21 [mask.bin radiusFrac] [key=value ...]
// in.bin: int32 w, h, n, then n frames of I420 (Y, U, V planes).
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

#include "../app/src/main/cpp/engine.h"

int main(int argc, char** argv) {
    if (argc < 3) return 1;
    FILE* f = fopen(argv[1], "rb");
    if (!f) return 2;
    int hdr[3];
    if (fread(hdr, 4, 3, f) != 3) return 3;
    int w = hdr[0], h = hdr[1], n = hdr[2];
    netra::Engine e(w, h);
    std::vector<uint8_t> y((size_t)w * h), u((size_t)w * h / 4), v((size_t)w * h / 4);
    for (int i = 0; i < n; i++) {
        if (fread(y.data(), 1, y.size(), f) != y.size()) return 4;
        if (fread(u.data(), 1, u.size(), f) != u.size()) return 4;
        if (fread(v.data(), 1, v.size(), f) != v.size()) return 4;
        e.addFrame(y.data(), w, u.data(), v.data(), w / 2, 1);
    }
    fclose(f);
    netra::Params p;
    const char* maskPath = nullptr;
    float radius = 0;
    for (int i = 3; i < argc; i++) {
        char* eq = strchr(argv[i], '=');
        if (!eq) {
            if (!maskPath) maskPath = argv[i];
            else radius = (float)atof(argv[i]);
            continue;
        }
        *eq = 0;
        float val = (float)atof(eq + 1);
        if (!strcmp(argv[i], "gain")) p.exposureGain = val;
        else if (!strcmp(argv[i], "auto")) p.autoBright = val;
        else if (!strcmp(argv[i], "shadows")) p.shadows = val;
        else if (!strcmp(argv[i], "contrast")) p.contrast = val;
        else if (!strcmp(argv[i], "sat")) p.saturation = val;
        else if (!strcmp(argv[i], "sharpen")) p.sharpen = val;
        else if (!strcmp(argv[i], "nr")) p.lumaNR = val;
        else if (!strcmp(argv[i], "chroma")) p.chromaPasses = (int)val;
    }
    auto t0 = std::chrono::steady_clock::now();
    e.process(p);
    auto t1 = std::chrono::steady_clock::now();
    if (maskPath) {
        FILE* m = fopen(maskPath, "rb");
        int mh[2];
        if (!m || fread(mh, 4, 2, m) != 2) return 5;
        std::vector<float> mask((size_t)mh[0] * mh[1]);
        if (fread(mask.data(), 4, mask.size(), m) != mask.size()) return 5;
        fclose(m);
        e.applyBokeh(mask.data(), mh[0], mh[1], radius, 6.0f);
    }
    auto t2 = std::chrono::steady_clock::now();
    std::vector<uint8_t> out((size_t)e.width() * e.height() * 3 / 2);
    e.toNV21(out.data());
    FILE* o = fopen(argv[2], "wb");
    fwrite(out.data(), 1, out.size(), o);
    fclose(o);
    printf("%s | process %.2fs bokeh %.2fs\n", e.info().c_str(),
           std::chrono::duration<double>(t1 - t0).count(),
           std::chrono::duration<double>(t2 - t1).count());
    return 0;
}
