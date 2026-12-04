#include "engine.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <thread>

namespace netra {

// ---------------------------------------------------------------- helpers

static int threadCount() {
    unsigned n = std::thread::hardware_concurrency();
    if (n < 1) n = 1;
    if (n > 8) n = 8;
    return (int)n;
}

template <class F>
static void prows(int n, F&& f) {
    int T = std::min(threadCount(), std::max(1, n / 4));
    if (T <= 1) {
        f(0, n);
        return;
    }
    std::vector<std::thread> th;
    int chunk = (n + T - 1) / T;
    for (int t = 0; t < T; t++) {
        int a = t * chunk, b = std::min(n, a + chunk);
        if (a >= b) break;
        th.emplace_back([a, b, &f] { f(a, b); });
    }
    for (auto& x : th) x.join();
}

static inline float clamp01(float v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }
static inline int clampi(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

static Img8 down2(const Img8& s) {
    Img8 o;
    o.w = std::max(1, s.w / 2);
    o.h = std::max(1, s.h / 2);
    o.d.resize((size_t)o.w * o.h);
    prows(o.h, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            int y0 = std::min(2 * y, s.h - 1), y1 = std::min(2 * y + 1, s.h - 1);
            const uint8_t* r0 = &s.d[(size_t)y0 * s.w];
            const uint8_t* r1 = &s.d[(size_t)y1 * s.w];
            uint8_t* dst = &o.d[(size_t)y * o.w];
            for (int x = 0; x < o.w; x++) {
                int x0 = std::min(2 * x, s.w - 1), x1 = std::min(2 * x + 1, s.w - 1);
                dst[x] = (uint8_t)((r0[x0] + r0[x1] + r1[x0] + r1[x1] + 2) >> 2);
            }
        }
    });
    return o;
}

// 3x3 box sums with clamped edges.
static void box3(const uint8_t* src, int w, int h, std::vector<uint16_t>& out) {
    out.resize((size_t)w * h);
    std::vector<uint16_t> tmp((size_t)w * h);
    prows(h, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            const uint8_t* s = src + (size_t)y * w;
            uint16_t* t = &tmp[(size_t)y * w];
            if (w == 1) {
                t[0] = (uint16_t)(3 * s[0]);
                continue;
            }
            t[0] = (uint16_t)(2 * s[0] + s[1]);
            for (int x = 1; x < w - 1; x++) t[x] = (uint16_t)(s[x - 1] + s[x] + s[x + 1]);
            t[w - 1] = (uint16_t)(s[w - 2] + 2 * s[w - 1]);
        }
    });
    prows(h, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            const uint16_t* t0 = &tmp[(size_t)std::max(0, y - 1) * w];
            const uint16_t* t1 = &tmp[(size_t)y * w];
            const uint16_t* t2 = &tmp[(size_t)std::min(h - 1, y + 1) * w];
            uint16_t* o = &out[(size_t)y * w];
            for (int x = 0; x < w; x++) o[x] = (uint16_t)(t0[x] + t1[x] + t2[x]);
        }
    });
}

// Mean filter with radius r on a small float image (windows shrink at the edges).
static void boxMean(const std::vector<float>& src, std::vector<float>& dst, int w, int h, int r) {
    std::vector<float> tmp((size_t)w * h);
    dst.resize((size_t)w * h);
    prows(h, [&](int a, int b) {
        std::vector<double> pre(w + 1);
        for (int y = a; y < b; y++) {
            const float* s = &src[(size_t)y * w];
            pre[0] = 0;
            for (int x = 0; x < w; x++) pre[x + 1] = pre[x] + s[x];
            float* t = &tmp[(size_t)y * w];
            for (int x = 0; x < w; x++) {
                int x0 = std::max(0, x - r), x1 = std::min(w, x + r + 1);
                t[x] = (float)((pre[x1] - pre[x0]) / (x1 - x0));
            }
        }
    });
    prows(w, [&](int a, int b) {
        std::vector<double> pre(h + 1);
        for (int x = a; x < b; x++) {
            pre[0] = 0;
            for (int y = 0; y < h; y++) pre[y + 1] = pre[y] + tmp[(size_t)y * w + x];
            for (int y = 0; y < h; y++) {
                int y0 = std::max(0, y - r), y1 = std::min(h, y + r + 1);
                dst[(size_t)y * w + x] = (float)((pre[y1] - pre[y0]) / (y1 - y0));
            }
        }
    });
}

// Guided filter: smooths p while following the edges of guide I. Values expected in 0..1.
static void guidedFilter(const std::vector<float>& I, const std::vector<float>& p,
                         std::vector<float>& q, int w, int h, int r, float eps) {
    size_t n = (size_t)w * h;
    std::vector<float> mI, mp, mIp, mII, tmp(n);
    boxMean(I, mI, w, h, r);
    boxMean(p, mp, w, h, r);
    for (size_t i = 0; i < n; i++) tmp[i] = I[i] * p[i];
    boxMean(tmp, mIp, w, h, r);
    for (size_t i = 0; i < n; i++) tmp[i] = I[i] * I[i];
    boxMean(tmp, mII, w, h, r);
    std::vector<float> a(n), b(n), ma, mb;
    for (size_t i = 0; i < n; i++) {
        float var = mII[i] - mI[i] * mI[i];
        float cov = mIp[i] - mI[i] * mp[i];
        a[i] = cov / (var + eps);
        b[i] = mp[i] - a[i] * mI[i];
    }
    boxMean(a, ma, w, h, r);
    boxMean(b, mb, w, h, r);
    q.resize(n);
    for (size_t i = 0; i < n; i++) q[i] = ma[i] * I[i] + mb[i];
}

static inline float bilinear(const float* img, int w, int h, float fx, float fy) {
    if (fx < 0) fx = 0;
    if (fy < 0) fy = 0;
    if (fx > w - 1) fx = (float)(w - 1);
    if (fy > h - 1) fy = (float)(h - 1);
    int x0 = (int)fx, y0 = (int)fy;
    int x1 = std::min(w - 1, x0 + 1), y1 = std::min(h - 1, y0 + 1);
    float ax = fx - x0, ay = fy - y0;
    const float* r0 = img + (size_t)y0 * w;
    const float* r1 = img + (size_t)y1 * w;
    float top = r0[x0] + (r0[x1] - r0[x0]) * ax;
    float bot = r1[x0] + (r1[x1] - r1[x0]) * ax;
    return top + (bot - top) * ay;
}

// ---------------------------------------------------------------- alignment

static const int CELL = 16;  // displacement grid step
static const int EXT = 8;    // match window = cell extended by EXT on every side
static const int LEVELS = 6; // pyramid levels (scale 1 .. 1/32)

struct Field {
    int gw = 0, gh = 0;
    std::vector<int16_t> dx, dy;
    std::vector<float> mad;  // mean abs difference at the chosen displacement
};

static inline uint32_t sadBlock(const uint8_t* a, const uint8_t* b, int stride, int bw, int bh) {
    uint32_t s = 0;
    for (int y = 0; y < bh; y++) {
        const uint8_t* pa = a + (size_t)y * stride;
        const uint8_t* pb = b + (size_t)y * stride;
        uint32_t r = 0;
        for (int x = 0; x < bw; x++) r += (uint32_t)std::abs((int)pa[x] - (int)pb[x]);
        s += r;
    }
    return s;
}

static void alignLevel(const Img8& ref, const Img8& alt, const Field* parent, int radius,
                       Field& out) {
    int w = ref.w, h = ref.h;
    out.gw = (w + CELL - 1) / CELL;
    out.gh = (h + CELL - 1) / CELL;
    size_t n = (size_t)out.gw * out.gh;
    out.dx.assign(n, 0);
    out.dy.assign(n, 0);
    out.mad.assign(n, 0);
    prows(out.gh, [&](int a, int b) {
        for (int cy = a; cy < b; cy++) {
            for (int cx = 0; cx < out.gw; cx++) {
                int x0 = std::max(0, cx * CELL - EXT), x1 = std::min(w, cx * CELL + CELL + EXT);
                int y0 = std::max(0, cy * CELL - EXT), y1 = std::min(h, cy * CELL + CELL + EXT);
                int bw = x1 - x0, bh = y1 - y0;
                int ix = 0, iy = 0;
                if (parent) {
                    int px = std::min(cx / 2, parent->gw - 1), py = std::min(cy / 2, parent->gh - 1);
                    ix = 2 * parent->dx[(size_t)py * parent->gw + px];
                    iy = 2 * parent->dy[(size_t)py * parent->gw + px];
                }
                ix = clampi(ix, -x0, w - x1);
                iy = clampi(iy, -y0, h - y1);
                const uint8_t* pr = &ref.d[(size_t)y0 * w + x0];
                uint32_t best = UINT32_MAX, bestRaw = 0;
                int bdx = ix, bdy = iy;
                float penUnit = 0.08f * bw * bh;
                for (int ddy = -radius; ddy <= radius; ddy++) {
                    int dy = iy + ddy;
                    if (y0 + dy < 0 || y1 + dy > h) continue;
                    for (int ddx = -radius; ddx <= radius; ddx++) {
                        int dx = ix + ddx;
                        if (x0 + dx < 0 || x1 + dx > w) continue;
                        uint32_t c = sadBlock(pr, &alt.d[(size_t)(y0 + dy) * w + x0 + dx], w, bw, bh);
                        uint32_t tot = c + (uint32_t)(penUnit * (std::abs(ddx) + std::abs(ddy)));
                        if (tot < best) {
                            best = tot;
                            bestRaw = c;
                            bdx = dx;
                            bdy = dy;
                        }
                    }
                }
                size_t gi = (size_t)cy * out.gw + cx;
                out.dx[gi] = (int16_t)bdx;
                out.dy[gi] = (int16_t)bdy;
                out.mad[gi] = (float)bestRaw / (float)(bw * bh);
            }
        }
    });
}

static void alignFrame(const Frame& ref, const Frame& alt, Field& out) {
    int levels = (int)ref.pyr.size();
    Field prev, cur;
    for (int l = levels - 1; l >= 0; l--) {
        int radius = (l == levels - 1) ? 4 : (l == 0 ? 1 : 2);
        alignLevel(ref.pyr[l], alt.pyr[l], l == levels - 1 ? nullptr : &prev, radius, cur);
        std::swap(prev, cur);
    }
    out = std::move(prev);
}

// Warp a plane with the per-cell displacement field (integer shifts, clamped at the edges).
static void warpPlane(const uint8_t* src, int w, int h, const Field& f, int cell, int shift,
                      uint8_t* dst) {
    prows(f.gh, [&](int a, int b) {
        for (int cy = a; cy < b; cy++) {
            for (int cx = 0; cx < f.gw; cx++) {
                size_t gi = (size_t)cy * f.gw + cx;
                int dx = f.dx[gi] / shift, dy = f.dy[gi] / shift;
                int x0 = cx * cell, y0 = cy * cell;
                int x1 = std::min(w, x0 + cell), y1 = std::min(h, y0 + cell);
                if (x0 >= w || y0 >= h) continue;
                bool inside = x0 + dx >= 0 && x1 + dx <= w && y0 + dy >= 0 && y1 + dy <= h;
                for (int y = y0; y < y1; y++) {
                    uint8_t* d = dst + (size_t)y * w + x0;
                    if (inside) {
                        memcpy(d, src + (size_t)(y + dy) * w + x0 + dx, (size_t)(x1 - x0));
                    } else {
                        int sy = clampi(y + dy, 0, h - 1);
                        for (int x = x0; x < x1; x++)
                            d[x - x0] = src[(size_t)sy * w + clampi(x + dx, 0, w - 1)];
                    }
                }
            }
        }
    });
}

// ---------------------------------------------------------------- engine

Engine::Engine(int w, int h) : w_(w & ~1), h_(h & ~1), cw_(w_ / 2), ch_(h_ / 2) {}

void Engine::addFrame(const uint8_t* y, int yRowStride, const uint8_t* u, const uint8_t* v,
                      int uvRowStride, int uvPixelStride) {
    Frame f;
    f.pyr.resize(1);
    Img8& l0 = f.pyr[0];
    l0.w = w_;
    l0.h = h_;
    l0.d.resize((size_t)w_ * h_);
    for (int r = 0; r < h_; r++) memcpy(&l0.d[(size_t)r * w_], y + (size_t)r * yRowStride, (size_t)w_);
    f.u.resize((size_t)cw_ * ch_);
    f.v.resize((size_t)cw_ * ch_);
    for (int r = 0; r < ch_; r++) {
        const uint8_t* su = u + (size_t)r * uvRowStride;
        const uint8_t* sv = v + (size_t)r * uvRowStride;
        uint8_t* du = &f.u[(size_t)r * cw_];
        uint8_t* dv = &f.v[(size_t)r * cw_];
        if (uvPixelStride == 1) {
            memcpy(du, su, (size_t)cw_);
            memcpy(dv, sv, (size_t)cw_);
        } else {
            for (int x = 0; x < cw_; x++) {
                du[x] = su[(size_t)x * uvPixelStride];
                dv[x] = sv[(size_t)x * uvPixelStride];
            }
        }
    }
    frames_.push_back(std::move(f));
}

static double sharpnessOf(const Img8& im) {
    double s = 0;
    for (int y = 1; y < im.h; y += 2) {
        const uint8_t* r = &im.d[(size_t)y * im.w];
        const uint8_t* rp = r - im.w;
        uint32_t acc = 0;
        for (int x = 1; x < im.w; x++) acc += (uint32_t)(std::abs(r[x] - r[x - 1]) + std::abs(r[x] - rp[x]));
        s += acc;
    }
    return s;
}

void Engine::process(const Params& p) {
    const int N = (int)frames_.size();
    if (N == 0) return;
    const size_t npx = (size_t)w_ * h_, ncx = (size_t)cw_ * ch_;

    // Pyramids.
    int levels = LEVELS;
    while (levels > 1 && (std::min(w_, h_) >> (levels - 1)) < 48) levels--;
    for (auto& f : frames_)
        for (int l = 1; l < levels; l++) f.pyr.push_back(down2(f.pyr[l - 1]));

    // Reference = sharpest frame.
    int refIdx = 0;
    if (N > 1) {
        double best = -1;
        int lv = std::min(1, levels - 1);
        for (int i = 0; i < N; i++) {
            double s = sharpnessOf(frames_[i].pyr[lv]);
            if (s > best) {
                best = s;
                refIdx = i;
            }
        }
    }
    Frame& ref = frames_[refIdx];
    const uint8_t* refY = ref.pyr[0].d.data();

    // Align every other frame to the reference.
    std::vector<Field> fields(N);
    for (int i = 0; i < N; i++)
        if (i != refIdx) alignFrame(ref, frames_[i], fields[i]);

    // The alternate frames only need their full-resolution plane from here on.
    for (int i = 0; i < N; i++)
        if (i != refIdx) {
            frames_[i].pyr.resize(1);
            frames_[i].pyr.shrink_to_fit();
        }

    // Noise model: sigma as a function of luma, from the residuals of well-matched flat cells.
    float sigmaLut[256];
    {
        const int BINS = 8;
        std::vector<float> bins[BINS];
        if (N > 1) {
            // mean luma of every 16x16 cell of the reference
            const Field& f0 = fields[refIdx == 0 ? 1 : 0];
            std::vector<uint8_t> means((size_t)f0.gw * f0.gh);
            for (int cy = 0; cy < f0.gh; cy++)
                for (int cx = 0; cx < f0.gw; cx++) {
                    int x1 = std::min(w_, cx * CELL + CELL), y1 = std::min(h_, cy * CELL + CELL);
                    uint32_t acc = 0, cnt = 0;
                    for (int y = cy * CELL; y < y1; y += 2)
                        for (int x = cx * CELL; x < x1; x += 2) {
                            acc += refY[(size_t)y * w_ + x];
                            cnt++;
                        }
                    means[(size_t)cy * f0.gw + cx] = (uint8_t)(cnt ? acc / cnt : 0);
                }
            for (int i = 0; i < N; i++) {
                if (i == refIdx) continue;
                const Field& f = fields[i];
                for (size_t k = 0; k < means.size() && k < f.mad.size(); k++)
                    bins[std::min(BINS - 1, means[k] * BINS / 256)].push_back(f.mad[k]);
            }
        }
        if (N == 1) {
            // No second frame to compare with: use the spread inside the flattest 8x8 blocks.
            for (int by = 0; by + 8 <= h_; by += 8)
                for (int bx = 0; bx + 8 <= w_; bx += 8) {
                    uint32_t sm = 0, sq = 0;
                    for (int y = by; y < by + 8; y++) {
                        const uint8_t* r = refY + (size_t)y * w_ + bx;
                        for (int x = 0; x < 8; x++) {
                            sm += r[x];
                            sq += (uint32_t)r[x] * r[x];
                        }
                    }
                    float mean = sm / 64.0f;
                    float var = sq / 64.0f - mean * mean;
                    // stored as an equivalent mean-abs-difference so the code below is shared
                    bins[std::min(BINS - 1, (int)mean * BINS / 256)].push_back(std::sqrt(std::max(0.0f, var)) * 1.128f * 1.15f);
                }
        }
        float sig[BINS];
        bool ok[BINS];
        bool any = false;
        for (int b = 0; b < BINS; b++) {
            ok[b] = bins[b].size() >= 40;
            if (ok[b]) {
                size_t k = bins[b].size() / 5;
                std::nth_element(bins[b].begin(), bins[b].begin() + k, bins[b].end());
                sig[b] = std::max(0.6f, bins[b][k] * 0.886f);
                any = true;
            }
        }
        for (int b = 0; b < BINS; b++) {
            if (ok[b]) continue;
            if (!any) {
                sig[b] = 2.0f;
                continue;
            }
            int bestD = 99;
            for (int c = 0; c < BINS; c++)
                if (ok[c] && std::abs(c - b) < bestD) {
                    bestD = std::abs(c - b);
                    sig[b] = sig[c];
                }
        }
        for (int v = 0; v < 256; v++) {
            float pos = (v - 16.0f) / 32.0f;  // bin centres at 16, 48, ...
            int b0 = clampi((int)std::floor(pos), 0, BINS - 1), b1 = std::min(BINS - 1, b0 + 1);
            float t = clamp01(pos - b0);
            sigmaLut[v] = sig[b0] + (sig[b1] - sig[b0]) * t;
        }
    }

    // Merge.
    std::vector<float> sumY(npx), wsum(npx, 1.0f), sumU(ncx), sumV(ncx), wsumC(ncx, 1.0f);
    for (size_t i = 0; i < npx; i++) sumY[i] = refY[i];
    for (size_t i = 0; i < ncx; i++) {
        sumU[i] = ref.u[i];
        sumV[i] = ref.v[i];
    }
    double usedFrames = 1.0;
    if (N > 1) {
        const float T0 = 1.9f, T1 = 3.8f;       // fine-scale thresholds (in sigmas)
        const float C0 = 0.7f, C1 = 1.4f;       // coarse-scale thresholds
        float t1s[256], inv[256], c1s[256], cinv[256];
        for (int v = 0; v < 256; v++) {
            t1s[v] = T1 * sigmaLut[v];
            inv[v] = 1.0f / ((T1 - T0) * sigmaLut[v]);
            c1s[v] = C1 * sigmaLut[v] + 0.35f;
            cinv[v] = 1.0f / ((C1 - C0) * sigmaLut[v]);
        }
        std::vector<uint16_t> sRef, sAlt, sRefC, sAltC, sRefU, sRefV, sAltU, sAltV;
        box3(refY, w_, h_, sRef);
        int l2 = std::min(2, levels - 1);
        const Img8& refL2 = ref.pyr[l2];
        int w2 = refL2.w, h2 = refL2.h, sh2 = l2;
        box3(refL2.d.data(), w2, h2, sRefC);
        box3(ref.u.data(), cw_, ch_, sRefU);
        box3(ref.v.data(), cw_, ch_, sRefV);

        Img8 al;
        al.w = w_;
        al.h = h_;
        al.d.resize(npx);
        std::vector<uint8_t> alU(ncx), alV(ncx), wmap(npx);
        std::vector<float> wc((size_t)w2 * h2);

        for (int i = 0; i < N; i++) {
            if (i == refIdx) continue;
            {
                Frame& fr = frames_[i];
                const Field& fld = fields[i];
                warpPlane(fr.pyr[0].d.data(), w_, h_, fld, CELL, 1, al.d.data());
                warpPlane(fr.u.data(), cw_, ch_, fld, CELL / 2, 2, alU.data());
                warpPlane(fr.v.data(), cw_, ch_, fld, CELL / 2, 2, alV.data());
                fr = Frame();  // release this frame's memory as soon as it is warped
            }

            // Coarse consistency (catches low-contrast motion).
            Img8 c = al;
            for (int l = 0; l < l2; l++) c = down2(c);
            box3(c.d.data(), w2, h2, sAltC);
            for (size_t k = 0; k < (size_t)w2 * h2; k++) {
                int rv = sRefC[k] / 9;
                float d = std::abs((int)sRefC[k] - (int)sAltC[k]) * (1.0f / 9.0f);
                wc[k] = clamp01((c1s[rv] - d) * cinv[rv]);
            }

            box3(al.d.data(), w_, h_, sAlt);
            double fsum = 0;
            std::vector<double> part(h_, 0.0);
            prows(h_, [&](int a, int b) {
                for (int y = a; y < b; y++) {
                    const uint16_t* r = &sRef[(size_t)y * w_];
                    const uint16_t* s = &sAlt[(size_t)y * w_];
                    const uint8_t* av = &al.d[(size_t)y * w_];
                    const float* wcr = &wc[(size_t)std::min(y >> sh2, h2 - 1) * w2];
                    float* sy = &sumY[(size_t)y * w_];
                    float* ws = &wsum[(size_t)y * w_];
                    uint8_t* wm = &wmap[(size_t)y * w_];
                    float acc = 0;
                    for (int x = 0; x < w_; x++) {
                        int rv = (r[x] * 7282) >> 16;  // /9
                        float d = std::abs((int)r[x] - (int)s[x]) * (1.0f / 9.0f);
                        float wgt = clamp01((t1s[rv] - d) * inv[rv]) * wcr[std::min(x >> sh2, w2 - 1)];
                        sy[x] += wgt * av[x];
                        ws[x] += wgt;
                        wm[x] = (uint8_t)(wgt * 255.0f + 0.5f);
                        acc += wgt;
                    }
                    part[y] = acc;
                }
            });
            for (int y = 0; y < h_; y++) fsum += part[y];
            usedFrames += fsum / (double)npx;

            box3(alU.data(), cw_, ch_, sAltU);
            box3(alV.data(), cw_, ch_, sAltV);
            prows(ch_, [&](int a, int b) {
                for (int y = a; y < b; y++) {
                    const uint8_t* w0 = &wmap[(size_t)(2 * y) * w_];
                    const uint8_t* w1 = &wmap[(size_t)(2 * y + 1) * w_];
                    const uint8_t* ry = refY + (size_t)(2 * y) * w_;
                    size_t o = (size_t)y * cw_;
                    for (int x = 0; x < cw_; x++) {
                        float wl = (w0[2 * x] + w0[2 * x + 1] + w1[2 * x] + w1[2 * x + 1]) * (1.0f / 1020.0f);
                        float sg = sigmaLut[ry[2 * x]];
                        float dc = (std::abs((int)sRefU[o + x] - (int)sAltU[o + x]) +
                                    std::abs((int)sRefV[o + x] - (int)sAltV[o + x])) * (1.0f / 9.0f);
                        float wgt = wl * clamp01((4.0f * sg + 2.0f - dc) / (2.0f * sg + 1.0f));
                        sumU[o + x] += wgt * alU[o + x];
                        sumV[o + x] += wgt * alV[o + x];
                        wsumC[o + x] += wgt;
                    }
                }
            });
        }
    }
    frames_.clear();
    frames_.shrink_to_fit();

    std::vector<float> Ym(npx);
    for (size_t i = 0; i < npx; i++) Ym[i] = sumY[i] / wsum[i];
    U_.resize(ncx);
    V_.resize(ncx);
    for (size_t i = 0; i < ncx; i++) {
        U_[i] = sumU[i] / wsumC[i];
        V_[i] = sumV[i] / wsumC[i];
    }
    sumY = std::vector<float>();
    sumU = std::vector<float>();
    sumV = std::vector<float>();

    // ---- spatial luma denoise, stronger where fewer frames were merged.
    // Two passes (fine, then a wider one for clumpy grain); a little of the original
    // texture is blended back so the result does not look plastic.
    std::vector<float> Yn(npx);
    if (p.lumaNR > 0.01f) {
        float k = 4.0f * p.lumaNR;
        std::vector<float> Ya(npx);
        for (int pass = 0; pass < 2; pass++) {
            const std::vector<float>& src = pass == 0 ? Ym : Ya;
            std::vector<float>& dst = pass == 0 ? Ya : Yn;
            const int st = pass == 0 ? 1 : 2;
            const float kk = pass == 0 ? k : 0.6f * k;
            const int m = 2 * st + 1;
            prows(h_, [&](int a0, int b0) {
                for (int y = a0; y < b0; y++) {
                    for (int x = 0; x < w_; x++) {
                        size_t i = (size_t)y * w_ + x;
                        float c = src[i];
                        float sres = sigmaLut[clampi((int)Ym[i], 0, 255)] / std::sqrt(wsum[i]);
                        float hh = kk * sres;
                        if (hh < 0.35f || y < m || y >= h_ - m || x < m || x >= w_ - m) {
                            dst[i] = c;
                            continue;
                        }
                        // compare neighbours against a small local mean, not the noisy centre pixel
                        float cm = (src[i - w_ - 1] + src[i - w_] + src[i - w_ + 1] + src[i - 1] + 2.0f * c +
                                    src[i + 1] + src[i + w_ - 1] + src[i + w_] + src[i + w_ + 1]) * 0.1f;
                        // ...but never move the reference far from the pixel, so thin detail survives
                        float lim = 0.6f * hh, off = cm - c;
                        cm = c + (off > lim ? lim : (off < -lim ? -lim : off));
                        float ih2 = 1.0f / (hh * hh);
                        float acc = 0, wacc = 0;
                        for (int dy = -2; dy <= 2; dy++) {
                            const float* row = &src[i + (ptrdiff_t)dy * st * w_];
                            for (int dx = -2; dx <= 2; dx++) {
                                float v = row[dx * st];
                                float d = v - cm;
                                float wv = 1.0f - d * d * ih2;
                                if (wv > 0) {
                                    wv *= wv;
                                    acc += wv * v;
                                    wacc += wv;
                                }
                            }
                        }
                        dst[i] = wacc > 1e-3f ? acc / wacc : c;
                    }
                }
            });
        }
        prows(h_, [&](int a0, int b0) {
            for (size_t i = (size_t)a0 * w_; i < (size_t)b0 * w_; i++) Yn[i] += 0.10f * (Ym[i] - Yn[i]);
        });
    } else {
        Yn = Ym;
    }

    // ---- chroma denoise (joint bilateral guided by half-res luma)
    if (p.chromaPasses > 0) {
        std::vector<float> Yh(ncx);
        prows(ch_, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < cw_; x++) {
                    size_t i = (size_t)(2 * y) * w_ + 2 * x;
                    Yh[(size_t)y * cw_ + x] = 0.25f * (Yn[i] + Yn[i + 1] + Yn[i + w_] + Yn[i + w_ + 1]);
                }
        });
        std::vector<float> U2(ncx), V2(ncx);
        for (int pass = 0; pass < p.chromaPasses; pass++) {
            prows(ch_, [&](int a, int b) {
                for (int y = a; y < b; y++)
                    for (int x = 0; x < cw_; x++) {
                        size_t i = (size_t)y * cw_ + x;
                        if (y < 2 || y >= ch_ - 2 || x < 2 || x >= cw_ - 2) {
                            U2[i] = U_[i];
                            V2[i] = V_[i];
                            continue;
                        }
                        float yc = Yh[i], uc = U_[i], vc = V_[i];
                        float sg = sigmaLut[clampi((int)yc, 0, 255)];
                        float iy = 1.0f / (3.0f * sg + 5.0f), ic = 1.0f / (4.0f * sg + 6.0f);
                        float au = 0, av = 0, wa = 0;
                        for (int dy = -2; dy <= 2; dy++)
                            for (int dx = -2; dx <= 2; dx++) {
                                size_t j = i + (ptrdiff_t)dy * cw_ + dx;
                                float dyv = std::fabs(Yh[j] - yc) * iy;
                                float dcv = (std::fabs(U_[j] - uc) + std::fabs(V_[j] - vc)) * ic;
                                float wv = (1.0f - dyv) * (1.0f - dcv);
                                if (dyv < 1 && dcv < 1) {
                                    au += wv * U_[j];
                                    av += wv * V_[j];
                                    wa += wv;
                                }
                            }
                        U2[i] = au / wa;
                        V2[i] = av / wa;
                    }
            });
            U_.swap(U2);
            V_.swap(V2);
        }
    }

    // ---- tone mapping: local shadow lift + exposure gain with highlight shoulder + S-curve
    float exposureGain = p.exposureGain;
    if (p.autoBright > 0) {
        double m = 0;
        for (size_t i = 0; i < npx; i += 7) m += Yn[i];
        m /= (double)((npx + 6) / 7);
        float gg = std::min(2.0f, std::max(1.0f, 80.0f / (float)std::max(1.0, m)));
        exposureGain *= 1.0f + p.autoBright * (std::pow(gg, 2.2f) - 1.0f);
    }
    std::vector<float>& Yt = Ym;  // reuse
    {
        int bw = std::max(2, w_ / 8), bh = std::max(2, h_ / 8);
        std::vector<float> ld((size_t)bw * bh), base;
        prows(bh, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < bw; x++) {
                    float s = 0;
                    for (int dy = 0; dy < 8; dy++) {
                        const float* r = &Yn[(size_t)std::min(h_ - 1, y * 8 + dy) * w_ + std::min(w_ - 8, x * 8)];
                        for (int dx = 0; dx < 8; dx++) s += r[dx];
                    }
                    ld[(size_t)y * bw + x] = s * (1.0f / (64.0f * 255.0f));
                }
        });
        guidedFilter(ld, ld, base, bw, bh, 10, 0.01f);

        float glut[257];
        for (int i = 0; i <= 256; i++) {
            float bn = std::max(0.02f, i / 256.0f);
            glut[i] = std::min(3.0f, std::pow(bn, -0.5f * p.shadows));
        }
        const int CN = 4096;
        std::vector<float> curve(CN);
        {
            float M = std::max(1.0f, exposureGain), knee = 0.6f;
            float pw = (M - knee) / (1.0f - knee);
            for (int i = 0; i < CN; i++) {
                float v = (i / 4.0f) / 255.0f;
                float lin = std::pow(v, 2.2f) * exposureGain;
                if (lin > knee) {
                    float t = clamp01((lin - knee) / (M - knee));
                    lin = knee + (1.0f - knee) * (1.0f - std::pow(1.0f - t, pw));
                }
                float g = std::pow(clamp01(lin), 1.0f / 2.2f);
                g = g - p.contrast * std::sin(6.2831853f * g) / 6.2831853f;
                curve[i] = 255.0f * clamp01(g);
            }
        }
        prows(h_, [&](int a, int b) {
            for (int y = a; y < b; y++) {
                float fy = (y + 0.5f) / 8.0f - 0.5f;
                for (int x = 0; x < w_; x++) {
                    size_t i = (size_t)y * w_ + x;
                    float bn = bilinear(base.data(), bw, bh, (x + 0.5f) / 8.0f - 0.5f, fy);
                    float g = glut[clampi((int)(bn * 256.0f), 0, 256)];
                    int idx = clampi((int)(Yn[i] * g * 4.0f + 0.5f), 0, CN - 1);
                    Yt[i] = curve[idx];
                }
            }
        });
        // Chroma follows the luma change so shadows keep their colour.
        prows(ch_, [&](int a, int b) {
            for (int y = a; y < b; y++)
                for (int x = 0; x < cw_; x++) {
                    size_t i = (size_t)(2 * y) * w_ + 2 * x, o = (size_t)y * cw_ + x;
                    float yin = Yn[i] + Yn[i + 1] + Yn[i + w_] + Yn[i + w_ + 1];
                    float yout = Yt[i] + Yt[i + 1] + Yt[i + w_] + Yt[i + w_ + 1];
                    float ratio = (yout + 32.0f) / (yin + 32.0f);
                    ratio = std::min(3.0f, std::max(0.5f, std::pow(ratio, 0.85f))) * p.saturation;
                    // roll saturation off near clipped highlights
                    float hl = clamp01((yout * 0.25f - 235.0f) / 20.0f);
                    ratio *= 1.0f - 0.6f * hl;
                    U_[o] = 128.0f + (U_[o] - 128.0f) * ratio;
                    V_[o] = 128.0f + (V_[o] - 128.0f) * ratio;
                }
        });
    }

    // ---- sharpening: unsharp mask with noise coring and overshoot clamp
    std::vector<float>& Yo = Yn;  // reuse
    if (p.sharpen > 0.01f) {
        std::vector<float> bl(npx);
        std::vector<float> tmp(npx);
        prows(h_, [&](int a, int b) {
            for (int y = a; y < b; y++) {
                const float* s = &Yt[(size_t)y * w_];
                float* t = &tmp[(size_t)y * w_];
                for (int x = 0; x < w_; x++) {
                    int xm2 = std::max(0, x - 2), xm1 = std::max(0, x - 1);
                    int xp1 = std::min(w_ - 1, x + 1), xp2 = std::min(w_ - 1, x + 2);
                    t[x] = (s[xm2] + s[xp2] + 4.0f * (s[xm1] + s[xp1]) + 6.0f * s[x]) * (1.0f / 16.0f);
                }
            }
        });
        prows(h_, [&](int a, int b) {
            for (int y = a; y < b; y++) {
                const float* r0 = &tmp[(size_t)std::max(0, y - 2) * w_];
                const float* r1 = &tmp[(size_t)std::max(0, y - 1) * w_];
                const float* r2 = &tmp[(size_t)y * w_];
                const float* r3 = &tmp[(size_t)std::min(h_ - 1, y + 1) * w_];
                const float* r4 = &tmp[(size_t)std::min(h_ - 1, y + 2) * w_];
                float* o = &bl[(size_t)y * w_];
                for (int x = 0; x < w_; x++)
                    o[x] = (r0[x] + r4[x] + 4.0f * (r1[x] + r3[x]) + 6.0f * r2[x]) * (1.0f / 16.0f);
            }
        });
        prows(h_, [&](int a, int b) {
            for (int y = a; y < b; y++) {
                for (int x = 0; x < w_; x++) {
                    size_t i = (size_t)y * w_ + x;
                    float c = Yt[i];
                    float d = c - bl[i];
                    float thr = 0.6f + 1.3f * sigmaLut[clampi((int)c, 0, 255)] / std::sqrt(wsum[i]);
                    float ad = std::fabs(d) - thr;
                    if (ad <= 0) {
                        Yo[i] = c;
                        continue;
                    }
                    float v = c + p.sharpen * (d > 0 ? ad : -ad) * 1.4f;
                    // clamp overshoot to the local range
                    float mn = c, mx = c;
                    int y0 = std::max(0, y - 1), y1 = std::min(h_ - 1, y + 1);
                    int x0 = std::max(0, x - 1), x1 = std::min(w_ - 1, x + 1);
                    for (int yy = y0; yy <= y1; yy++)
                        for (int xx = x0; xx <= x1; xx++) {
                            float q = Yt[(size_t)yy * w_ + xx];
                            if (q < mn) mn = q;
                            if (q > mx) mx = q;
                        }
                    float margin = 0.25f * (mx - mn) + 2.0f;
                    Yo[i] = std::min(mx + margin, std::max(mn - margin, v));
                }
            }
        });
    } else {
        Yo = Yt;
    }
    Y_ = std::move(Yo);
    for (auto& v : Y_) v = v < 0 ? 0 : (v > 255 ? 255 : v);

    char buf[160];
    snprintf(buf, sizeof(buf), "frames %d, merged %.1f avg, noise %.1f/%.1f/%.1f, gain %.2f", N,
             usedFrames, sigmaLut[32], sigmaLut[128], sigmaLut[220], exposureGain);
    info_ = buf;
}

static inline uint32_t yuv2argb(float y, float u, float v) {
    u -= 128.0f;
    v -= 128.0f;
    int r = clampi((int)(y + 1.402f * v + 0.5f), 0, 255);
    int g = clampi((int)(y - 0.344136f * u - 0.714136f * v + 0.5f), 0, 255);
    int b = clampi((int)(y + 1.772f * u + 0.5f), 0, 255);
    return 0xFF000000u | ((uint32_t)r << 16) | ((uint32_t)g << 8) | (uint32_t)b;
}

void Engine::preview(int scale, uint32_t* out) const {
    if (Y_.empty()) return;
    int ow = w_ / scale, oh = h_ / scale;
    for (int y = 0; y < oh; y++)
        for (int x = 0; x < ow; x++) {
            float s = 0;
            int n = 0;
            for (int dy = 0; dy < scale; dy += 2)
                for (int dx = 0; dx < scale; dx += 2) {
                    s += Y_[(size_t)(y * scale + dy) * w_ + x * scale + dx];
                    n++;
                }
            int cx = std::min(cw_ - 1, (x * scale + scale / 2) / 2), cy = std::min(ch_ - 1, (y * scale + scale / 2) / 2);
            out[(size_t)y * ow + x] = yuv2argb(s / n, U_[(size_t)cy * cw_ + cx], V_[(size_t)cy * cw_ + cx]);
        }
}

void Engine::applyBokeh(const float* mask, int mw, int mh, float radiusFrac, float highlightBoost) {
    if (Y_.empty() || mw < 2 || mh < 2) return;
    // 1) refine the mask against image edges at quarter resolution
    int qw = w_ / 4, qh = h_ / 4;
    std::vector<float> guide((size_t)qw * qh), mq((size_t)qw * qh), mref;
    prows(qh, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < qw; x++) {
                float s = 0;
                for (int dy = 0; dy < 4; dy++)
                    for (int dx = 0; dx < 4; dx++) s += Y_[(size_t)(y * 4 + dy) * w_ + x * 4 + dx];
                guide[(size_t)y * qw + x] = s * (1.0f / (16.0f * 255.0f));
                mq[(size_t)y * qw + x] = bilinear(mask, mw, mh, (x + 0.5f) * mw / qw - 0.5f, (y + 0.5f) * mh / qh - 0.5f);
            }
    });
    guidedFilter(guide, mq, mref, qw, qh, 6, 0.0015f);
    for (auto& m : mref) {
        float t = clamp01((m - 0.25f) / 0.5f);
        m = t * t * (3.0f - 2.0f * t);
    }

    // 2) weighted disc blur of the background at half resolution (linear light)
    int hw = cw_, hh = ch_;
    size_t hn = (size_t)hw * hh;
    float lin[256];
    for (int i = 0; i < 256; i++) lin[i] = std::pow(i / 255.0f, 2.2f);
    int R = std::max(1, (int)(radiusFrac * hw + 0.5f));
    size_t pstride = (size_t)hw + 1;
    std::vector<float> pA(pstride * hh), pU(pstride * hh), pV(pstride * hh), pW(pstride * hh), mh2(hn);
    prows(hh, [&](int a, int b) {
        for (int y = a; y < b; y++) {
            float* a0 = &pA[(size_t)y * pstride];
            float* u0 = &pU[(size_t)y * pstride];
            float* v0 = &pV[(size_t)y * pstride];
            float* w0 = &pW[(size_t)y * pstride];
            a0[0] = u0[0] = v0[0] = w0[0] = 0;
            double sa = 0, su = 0, sv = 0, sw = 0;
            for (int x = 0; x < hw; x++) {
                size_t i = (size_t)(2 * y) * w_ + 2 * x;
                float yv = 0.25f * (Y_[i] + Y_[i + 1] + Y_[i + w_] + Y_[i + w_ + 1]);
                float l = lin[clampi((int)(yv + 0.5f), 0, 255)];
                float m = bilinear(mref.data(), qw, qh, (x + 0.5f) * 0.5f - 0.5f, (y + 0.5f) * 0.5f - 0.5f);
                mh2[(size_t)y * hw + x] = m;
                float bg = (1.0f - m) * (1.0f - m);
                float wt = bg * (1.0f + highlightBoost * l * l * l) + 1e-4f;
                size_t c = (size_t)y * hw + x;
                sa += wt * l;
                su += wt * U_[c];
                sv += wt * V_[c];
                sw += wt;
                a0[x + 1] = (float)sa;
                u0[x + 1] = (float)su;
                v0[x + 1] = (float)sv;
                w0[x + 1] = (float)sw;
            }
        }
    });
    std::vector<int> span(2 * R + 1);
    for (int dy = -R; dy <= R; dy++) span[dy + R] = (int)std::sqrt((float)(R * R - dy * dy) + 0.5f);
    std::vector<float> bY(hn), bU(hn), bV(hn);
    prows(hh, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < hw; x++) {
                float sa = 0, su = 0, sv = 0, sw = 0;
                for (int dy = -R; dy <= R; dy++) {
                    int yy = y + dy;
                    if (yy < 0 || yy >= hh) continue;
                    int s = span[dy + R];
                    size_t lo = (size_t)yy * pstride + std::max(0, x - s);
                    size_t hi = (size_t)yy * pstride + std::min(hw, x + s + 1);
                    sa += pA[hi] - pA[lo];
                    su += pU[hi] - pU[lo];
                    sv += pV[hi] - pV[lo];
                    sw += pW[hi] - pW[lo];
                }
                size_t c = (size_t)y * hw + x;
                float iw = 1.0f / std::max(sw, 1e-6f);
                bY[c] = 255.0f * std::pow(clamp01(sa * iw), 1.0f / 2.2f);
                bU[c] = su * iw;
                bV[c] = sv * iw;
            }
    });
    pA = std::vector<float>();
    pU = std::vector<float>();
    pV = std::vector<float>();
    pW = std::vector<float>();

    // 3) composite
    prows(h_, [&](int a, int b) {
        for (int y = a; y < b; y++)
            for (int x = 0; x < w_; x++) {
                float hx = (x + 0.5f) * 0.5f - 0.5f, hy = (y + 0.5f) * 0.5f - 0.5f;
                float m = bilinear(mh2.data(), hw, hh, hx, hy);
                if (m >= 0.999f) continue;
                float yb = bilinear(bY.data(), hw, hh, hx, hy);
                size_t i = (size_t)y * w_ + x;
                Y_[i] = m * Y_[i] + (1.0f - m) * yb;
            }
    });
    for (size_t c = 0; c < hn; c++) {
        float m = mh2[c];
        U_[c] = m * U_[c] + (1.0f - m) * bU[c];
        V_[c] = m * V_[c] + (1.0f - m) * bV[c];
    }
}

void Engine::toNV21(uint8_t* out) const {
    if (Y_.empty()) return;
    size_t npx = (size_t)w_ * h_;
    for (size_t i = 0; i < npx; i++) out[i] = (uint8_t)clampi((int)(Y_[i] + 0.5f), 0, 255);
    uint8_t* vu = out + npx;
    size_t ncx = (size_t)cw_ * ch_;
    for (size_t i = 0; i < ncx; i++) {
        vu[2 * i] = (uint8_t)clampi((int)(V_[i] + 0.5f), 0, 255);
        vu[2 * i + 1] = (uint8_t)clampi((int)(U_[i] + 0.5f), 0, 255);
    }
}

}  // namespace netra
