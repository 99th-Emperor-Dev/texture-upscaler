#pragma once
#include <cstdint>
#include <string>
#include <vector>

constexpr int PAD = 16;   // must match pc/core.py

struct Img {              // interleaved RGB, 0..1
    int w = 0, h = 0;
    std::vector<float> d;
    Img() = default;
    Img(int w_, int h_) : w(w_), h(h_), d((size_t)w_ * h_ * 3) {}
    float *at(int x, int y) { return &d[((size_t)y * w + x) * 3]; }
    const float *at(int x, int y) const { return &d[((size_t)y * w + x) * 3]; }
};

struct Rgba {
    int w = 0, h = 0;
    std::vector<uint8_t> d;
};

constexpr int SMALL = 64; // must match pc/core.py

bool smallPicture(const Rgba &t, bool wraps);
bool stacked(const Rgba &t);
bool tilesAlong(const Rgba &t, bool vertical);
bool bleed(Rgba &t, uint8_t hidden[3]);
void restoreHidden(Rgba &t, const uint8_t hidden[3]);
void alphaRange(const std::vector<uint8_t> &a, int w, int h,
                std::vector<uint8_t> &least, std::vector<uint8_t> &most);
Img padTexture(const Img &s, bool wrapY, bool wrapX);
Img resize(const Img &s, int w, int h, bool lanczos);
void matchColour(Img &out, const Img &src, int scale);
std::vector<uint8_t> encodePng(const Rgba &t, bool alpha, bool small = false);
std::vector<uint8_t> encodeTga(const Rgba &t, bool alpha);
std::vector<uint8_t> encodeBmp(const Rgba &t, bool alpha);
