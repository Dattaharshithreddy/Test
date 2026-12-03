// Netra image engine: burst align + merge, denoise, tone mapping, sharpening, portrait blur.
// Pure C++ (no Android dependencies) so it can be tested on a desktop.
#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace netra {

struct Params {
    float exposureGain = 1.0f;  // linear gain applied in the tone stage (undo capture under-exposure)
    float autoBright = 0.0f;    // 0..1, night-style automatic brightening
    float shadows = 0.3f;       // 0..1, local shadow lift
    float contrast = 0.15f;     // 0..0.5, S-curve strength
    float saturation = 1.08f;
    float sharpen = 0.7f;       // unsharp amount
    float lumaNR = 0.5f;        // 0..1 spatial luma denoise strength
    int chromaPasses = 1;       // chroma denoise passes
};

struct Img8 {
    int w = 0, h = 0;
    std::vector<uint8_t> d;
};

struct Frame {
    std::vector<Img8> pyr;  // pyr[0] = full-res luma
    std::vector<uint8_t> u, v;
};

class Engine {
public:
    Engine(int w, int h);

    // Copies one YUV_420_888 frame. Planes may have row / pixel strides.
    void addFrame(const uint8_t* y, int yRowStride, const uint8_t* u, const uint8_t* v,
                  int uvRowStride, int uvPixelStride);
    int frameCount() const { return (int)frames_.size(); }

    // Align + merge all frames and finish the picture. Frames are released afterwards.
    void process(const Params& p);

    // Downscaled ARGB_8888 of the result, (w/scale) x (h/scale).
    void preview(int scale, uint32_t* argbOut) const;

    // Background blur. mask is subject probability (1 = keep sharp) in sensor orientation.
    // radiusFrac is the blur disc radius as a fraction of image width.
    void applyBokeh(const float* mask, int mw, int mh, float radiusFrac, float highlightBoost);

    void toNV21(uint8_t* out) const;

    int width() const { return w_; }
    int height() const { return h_; }
    const std::string& info() const { return info_; }

private:
    int w_, h_, cw_, ch_;
    std::vector<Frame> frames_;
    std::vector<float> Y_, U_, V_;  // finished planes, 0..255
    std::string info_;
};

}  // namespace netra
