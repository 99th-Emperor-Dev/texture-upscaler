// Image maths and file writers. The maths mirrors pc/core.py step for step.
#include "image.h"
#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <zlib.h>

// Icons, small faces and letters have too few pixels: the detailed models invent wrong features
// there. Only the visible part counts. Small solid textures that repeat are walls and floors.
bool smallPicture(const Rgba &t, bool wraps) {
    int x0 = t.w, x1 = -1, y0 = t.h, y1 = -1;
    bool solid = true;
    for (int y = 0; y < t.h; y++)
        for (int x = 0; x < t.w; x++) {
            uint8_t a = t.d[((size_t)y * t.w + x) * 4 + 3];
            solid = solid && a == t.d[3];
            if (!a) continue;
            x0 = std::min(x0, x); x1 = std::max(x1, x);
            y0 = std::min(y0, y); y1 = std::max(y1, y);
        }
    if (solid) return std::max(t.w, t.h) <= SMALL && !wraps;
    return std::max(x1 - x0, y1 - y0) < SMALL;
}

bool tilesAlong(const Rgba &t, bool vertical) {
    int n = vertical ? t.h : t.w, m = vertical ? t.w : t.h;
    if (n < 4) return false;
    auto px = [&](int i, int j) {
        return &t.d[(vertical ? (size_t)i * t.w + j : (size_t)j * t.w + i) * 4];
    };
    auto diff = [&](int a, int b) {
        double s = 0;
        for (int j = 0; j < m; j++)
            for (int c = 0; c < 4; c++) s += std::abs((int)px(a, j)[c] - px(b, j)[c]);
        return s / (m * 4.0);
    };
    double inside = 0;
    for (int i = 1; i < n; i++) inside += diff(i, i - 1);
    return diff(0, n - 1) <= inside / (n - 1) * 1.5 + 1.0;
}

// Grow visible colours into fully transparent pixels so edges get no dark halo, but only
// when the hidden pixels are one flat filler colour (otherwise the game may use them).
// Returns true if it changed them, and what their colour was.
bool bleed(Rgba &t, uint8_t hidden[3]) {
    size_t n = (size_t)t.w * t.h;
    const uint8_t *first = nullptr;
    double mean[3] = {0, 0, 0};
    size_t shown = 0;
    for (size_t i = 0; i < n; i++) {
        const uint8_t *p = &t.d[i * 4];
        if (p[3] == 0) {
            if (!first) first = p;
            else if (memcmp(first, p, 3) != 0) return false;
        } else {
            for (int c = 0; c < 3; c++) mean[c] += p[c];
            shown++;
        }
    }
    if (!first || !shown) return false;
    memcpy(hidden, first, 3);
    std::vector<uint8_t> known(n);
    std::vector<float> col(n * 3);
    for (size_t i = 0; i < n; i++) {
        known[i] = t.d[i * 4 + 3] != 0;
        for (int c = 0; c < 3; c++) col[i * 3 + c] = t.d[i * 4 + c];
    }
    for (int pass = 0; pass < PAD; pass++) {
        std::vector<uint8_t> next = known;
        bool any = false;
        for (int y = 0; y < t.h; y++)
            for (int x = 0; x < t.w; x++) {
                size_t i = (size_t)y * t.w + x;
                if (known[i]) continue;
                float s[3] = {0, 0, 0};
                int k = 0;
                for (int yy = std::max(0, y - 1); yy <= std::min(t.h - 1, y + 1); yy++)
                    for (int xx = std::max(0, x - 1); xx <= std::min(t.w - 1, x + 1); xx++) {
                        size_t j = (size_t)yy * t.w + xx;
                        if (!known[j]) continue;
                        for (int c = 0; c < 3; c++) s[c] += col[j * 3 + c];
                        k++;
                    }
                if (!k) continue;
                for (int c = 0; c < 3; c++) col[i * 3 + c] = s[c] / k;
                next[i] = 1;
                any = true;
            }
        known.swap(next);
        if (!any) break;
    }
    for (size_t i = 0; i < n; i++)
        if (t.d[i * 4 + 3] == 0)
            for (int c = 0; c < 3; c++)
                t.d[i * 4 + c] = (uint8_t)std::lrint(known[i] ? col[i * 3 + c] : mean[c] / shown);
    return true;
}

// Put the original hidden colour back, except within 2 pixels of anything visible. Some games add
// a texture's colour to the screen without looking at its alpha, and would show what bleed() grew.
void restoreHidden(Rgba &t, const uint8_t hidden[3]) {
    std::vector<uint8_t> row((size_t)t.w * t.h), seen((size_t)t.w * t.h);
    for (int y = 0; y < t.h; y++)
        for (int x = 0; x < t.w; x++)
            for (int xx = std::max(0, x - 2); xx <= std::min(t.w - 1, x + 2); xx++)
                row[(size_t)y * t.w + x] |= t.d[((size_t)y * t.w + xx) * 4 + 3] != 0;
    for (int y = 0; y < t.h; y++)
        for (int yy = std::max(0, y - 2); yy <= std::min(t.h - 1, y + 2); yy++)
            for (int x = 0; x < t.w; x++) seen[(size_t)y * t.w + x] |= row[(size_t)yy * t.w + x];
    for (size_t i = 0; i < seen.size(); i++)
        if (!seen[i]) memcpy(&t.d[i * 4], hidden, 3);
}

// Lowest and highest alpha in the 3x3 source pixels around each pixel. A straight, even side of a
// bar or box is cut off sharply: games stretch such edges, and a soft one becomes a stripe.
void alphaRange(const std::vector<uint8_t> &a, int w, int h,
                std::vector<uint8_t> &least, std::vector<uint8_t> &most) {
    auto at = [&](int x, int y) { return a[(size_t)y * w + x]; };
    int x0 = w, x1 = -1, y0 = h, y1 = -1;
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++)
            if (at(x, y)) {
                x0 = std::min(x0, x); x1 = std::max(x1, x);
                y0 = std::min(y0, y); y1 = std::max(y1, y);
            }
    if (x1 < 0) { x0 = y0 = 0; x1 = w - 1; y1 = h - 1; }
    bool top = true, bottom = true, left = true, right = true;
    for (int x = x0; x <= x1; x++) { top &= at(x, y0) == at(x0, y0); bottom &= at(x, y1) == at(x0, y1); }
    for (int y = y0; y <= y1; y++) { left &= at(x0, y) == at(x0, y0); right &= at(x1, y) == at(x1, y0); }
    if (!top) y0 = 0;
    if (!bottom) y1 = h - 1;
    if (!left) x0 = 0;
    if (!right) x1 = w - 1;
    least = most = std::vector<uint8_t>(a.size(), 0);
    for (int y = y0; y <= y1; y++)
        for (int x = x0; x <= x1; x++) least[(size_t)y * w + x] = most[(size_t)y * w + x] = at(x, y);
    for (int y = y0; y <= y1; y++)
        for (int x = x0; x <= x1; x++)
            for (int dy = -1; dy <= 1; dy++)
                for (int dx = -1; dx <= 1; dx++) {
                    uint8_t v = at(std::clamp(x + dx, x0, x1), std::clamp(y + dy, y0, y1));
                    size_t i = (size_t)y * w + x;
                    least[i] = std::min(least[i], v);
                    most[i] = std::max(most[i], v);
                }
}

Img padTexture(const Img &s, bool wrapY, bool wrapX) {
    auto idx = [](int i, int n, bool wrap) { return wrap ? ((i % n) + n) % n : std::clamp(i, 0, n - 1); };
    Img o(s.w + 2 * PAD, s.h + 2 * PAD);
    for (int y = 0; y < o.h; y++)
        for (int x = 0; x < o.w; x++)
            memcpy(o.at(x, y), s.at(idx(x - PAD, s.w, wrapX), idx(y - PAD, s.h, wrapY)), 12);
    return o;
}

struct Weights { std::vector<int> start; std::vector<std::vector<float>> k; };

static Weights weights(int in, int out, bool lanczos) {     // same filters as Pillow
    double scale = (double)in / out, fs = std::max(scale, 1.0), support = (lanczos ? 3.0 : 1.0) * fs;
    auto sinc = [](double x) { return x == 0 ? 1.0 : std::sin(M_PI * x) / (M_PI * x); };
    Weights r;
    for (int i = 0; i < out; i++) {
        double c = (i + 0.5) * scale;
        int a = std::max(0, (int)(c - support + 0.5)), b = std::min(in, (int)(c + support + 0.5));
        std::vector<float> k;
        double sum = 0;
        for (int j = a; j < b; j++) {
            double x = std::fabs((j + 0.5 - c) / fs);
            double v = lanczos ? (x < 3 ? sinc(x) * sinc(x / 3) : 0) : (x < 1 ? 1 - x : 0);
            k.push_back((float)v);
            sum += v;
        }
        for (auto &v : k) v = (float)(v / sum);
        r.start.push_back(a);
        r.k.push_back(std::move(k));
    }
    return r;
}

Img resize(const Img &s, int w, int h, bool lanczos) {
    if (s.w == w && s.h == h) return s;
    Weights wx = weights(s.w, w, lanczos), wy = weights(s.h, h, lanczos);
    Img t(w, s.h), o(w, h);
#pragma omp parallel for
    for (int y = 0; y < s.h; y++)
        for (int x = 0; x < w; x++) {
            float v[3] = {0, 0, 0};
            const float *p = s.at(wx.start[x], y);
            for (float k : wx.k[x]) { for (int c = 0; c < 3; c++) v[c] += k * p[c]; p += 3; }
            memcpy(t.at(x, y), v, 12);
        }
#pragma omp parallel for
    for (int y = 0; y < h; y++) {
        float *q = o.at(0, y);
        for (size_t j = 0; j < wy.k[y].size(); j++) {
            float k = wy.k[y][j];
            const float *p = t.at(0, wy.start[y] + (int)j);
            for (int i = 0; i < w * 3; i++) q[i] += k * p[i];
        }
    }
    return o;
}

void matchColour(Img &out, const Img &src, int scale) {
    Img d(src.w, src.h), b(src.w, src.h);
    float inv = 1.f / (scale * scale);
    for (int y = 0; y < out.h; y++)
        for (int x = 0; x < out.w; x++)
            for (int c = 0; c < 3; c++) d.at(x / scale, y / scale)[c] -= out.at(x, y)[c] * inv;
    for (size_t i = 0; i < d.d.size(); i++) d.d[i] += src.d[i];
    for (int y = 0; y < d.h; y++)
        for (int x = 0; x < d.w; x++)
            for (int yy = -2; yy <= 2; yy++)
                for (int xx = -2; xx <= 2; xx++) {
                    const float *p = d.at(std::clamp(x + xx, 0, d.w - 1), std::clamp(y + yy, 0, d.h - 1));
                    for (int c = 0; c < 3; c++) b.at(x, y)[c] += p[c] / 25;
                }
    Img up = resize(b, out.w, out.h, false);
    for (size_t i = 0; i < out.d.size(); i++) out.d[i] += up.d[i];
}

// ---------------------------------------------------------------- writers
static void be32(std::vector<uint8_t> &o, uint32_t v) {
    for (int s = 24; s >= 0; s -= 8) o.push_back(v >> s);
}
static void chunk(std::vector<uint8_t> &o, const char *type, const uint8_t *p, size_t n) {
    be32(o, (uint32_t)n);
    size_t at = o.size();
    o.insert(o.end(), type, type + 4);
    if (n) o.insert(o.end(), p, p + n);
    be32(o, (uint32_t)crc32(0, &o[at], (uInt)(n + 4)));
}

// True when red, green and blue hold different pictures, as in fonts with three letters in one place.
bool stacked(const Rgba &t) {
    double s[3] = {}, m[3] = {}, n = (double)t.h * (t.w - 1);
    for (int y = 0; y < t.h; y++)
        for (int x = 1; x < t.w; x++) {
            const uint8_t *q = &t.d[((size_t)y * t.w + x) * 4];
            double d[3];
            for (int c = 0; c < 3; c++) { d[c] = (double)q[c] - q[c - 4]; s[c] += d[c] * d[c]; }
            m[0] += d[0] * d[1]; m[1] += d[0] * d[2]; m[2] += d[1] * d[2];
        }
    if (n < 1) return false;
    for (double &v : s) { v = std::sqrt(v / n); if (v < 40) return false; }
    return std::abs(m[0] / n) < .35 * s[0] * s[1] && std::abs(m[1] / n) < .35 * s[0] * s[2] && std::abs(m[2] / n) < .35 * s[1] * s[2];
}

std::vector<uint8_t> encodePng(const Rgba &t, bool alpha, bool small) {
    uint8_t fewer[256];                                 // 128 shades, as in core.py: alpha stays exact
    for (int v = 0; v < 256; v++) fewer[v] = (uint8_t)(((v * 127 + 127) / 255 * 255 + 63) / 127);
    const int bpp = alpha ? 4 : 3;
    const size_t row = (size_t)t.w * bpp;
    std::vector<uint8_t> raw((row + 1) * t.h), cur(row), prev(row), test(row);
    for (int y = 0; y < t.h; y++) {
        for (int x = 0; x < t.w; x++) memcpy(&cur[(size_t)x * bpp], &t.d[((size_t)y * t.w + x) * 4], bpp);
        if (small) for (size_t i = 0; i < row; i++) if (i % bpp != 3) cur[i] = fewer[cur[i]];
        long best = -1;
        uint8_t *dst = &raw[(row + 1) * y];
        for (int f : {1, 2, 4}) {                       // Sub, Up, Paeth: keep the smallest
            long sum = 0;
            for (size_t i = 0; i < row; i++) {
                int a = i >= (size_t)bpp ? cur[i - bpp] : 0, b = prev[i], c = i >= (size_t)bpp ? prev[i - bpp] : 0, p;
                if (f == 1) p = a;
                else if (f == 2) p = b;
                else {
                    int e = a + b - c, pa = std::abs(e - a), pb = std::abs(e - b), pc = std::abs(e - c);
                    p = pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
                }
                test[i] = (uint8_t)(cur[i] - p);
                sum += std::abs((int)(int8_t)test[i]);
            }
            if (best < 0 || sum < best) {
                best = sum;
                dst[0] = (uint8_t)f;
                memcpy(dst + 1, test.data(), row);
            }
        }
        prev.swap(cur);
    }
    uLongf n = compressBound(raw.size());
    std::vector<uint8_t> z(n);
    if (compress2(z.data(), &n, raw.data(), raw.size(), small ? 7 : 5) != Z_OK) return {};
    std::vector<uint8_t> o = {0x89, 'P', 'N', 'G', 13, 10, 26, 10}, h;
    be32(h, t.w);
    be32(h, t.h);
    for (int v : {8, alpha ? 6 : 2, 0, 0, 0}) h.push_back((uint8_t)v);
    chunk(o, "IHDR", h.data(), h.size());
    chunk(o, "IDAT", z.data(), n);
    chunk(o, "IEND", nullptr, 0);
    return o;
}

static void bgr(std::vector<uint8_t> &o, const uint8_t *p, bool alpha) {
    o.push_back(p[2]); o.push_back(p[1]); o.push_back(p[0]);
    if (alpha) o.push_back(p[3]);
}

std::vector<uint8_t> encodeTga(const Rgba &t, bool alpha) {
    std::vector<uint8_t> o(18);
    o[2] = 2;
    o[12] = t.w; o[13] = t.w >> 8; o[14] = t.h; o[15] = t.h >> 8;
    o[16] = alpha ? 32 : 24;
    o[17] = 0x20 | (alpha ? 8 : 0);                      // top row first
    for (size_t i = 0; i < t.d.size(); i += 4) bgr(o, &t.d[i], alpha);
    return o;
}

std::vector<uint8_t> encodeBmp(const Rgba &t, bool alpha) {
    int bpp = alpha ? 4 : 3, row = (t.w * bpp + 3) / 4 * 4, head = alpha ? 14 + 108 : 14 + 40;
    std::vector<uint8_t> o(head);
    auto le = [&](int at, uint32_t v, int n) { for (int i = 0; i < n; i++) o[at + i] = v >> (8 * i); };
    o[0] = 'B'; o[1] = 'M';
    le(2, head + row * t.h, 4); le(10, head, 4); le(14, head - 14, 4);
    le(18, t.w, 4); le(22, t.h, 4); le(26, 1, 2); le(28, bpp * 8, 2);
    le(30, alpha ? 3 : 0, 4); le(34, row * t.h, 4);
    if (alpha) {
        le(54, 0xff0000, 4); le(58, 0xff00, 4); le(62, 0xff, 4); le(66, 0xff000000u, 4);
        le(70, 0x73524742, 4);
    }
    for (int y = t.h - 1; y >= 0; y--) {
        for (int x = 0; x < t.w; x++) bgr(o, &t.d[((size_t)y * t.w + x) * 4], alpha);
        while ((o.size() - head) % 4) o.push_back(0);
    }
    return o;
}
