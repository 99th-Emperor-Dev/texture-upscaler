#include "engine.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cpu.h>
#include <cstring>
#include <gpu.h>
#ifdef HAVE_ADRENOTOOLS
#include <adrenotools/driver.h>
#include <dlfcn.h>
#endif
extern "C" int vkshim_set(void *lib);
extern "C" int vkshim_used();

ncnn::Net *Engine::load(const std::string &model) {
    std::string key = model + (gpu ? fp16 ? ":g16" : ":g32" : ":c");
    auto &slot = nets[key];
    if (!slot) {
        auto n = std::make_unique<Net>();
        auto &o = n->net.opt;
        o.use_vulkan_compute = gpu;
        o.num_threads = std::max(1, ncnn::get_big_cpu_count());
        if (!fp16) o.use_fp16_packed = o.use_fp16_storage = o.use_fp16_arithmetic = false;
        if (n->net.load_param(mgr, ("models/" + model + ".param").c_str()) ||
            n->net.load_model(mgr, ("models/" + model + ".bin").c_str())) {
            error = "Could not load the AI model " + model;
            return nullptr;
        }
        slot = std::move(n);
    }
    return &slot->net;
}

bool Engine::tiles(const std::string &model, int ms, const Img &in, Img &out, bool &memory) {
    memory = false;
    ncnn::Net *net = load(model);
    if (!net) return false;
    out = Img(in.w * ms, in.h * ms);
    for (int y = 0; y < in.h; y += tile)
        for (int x = 0; x < in.w; x += tile) {
            if (cancel) { error = "cancelled"; return false; }
            int tw = std::min(tile, in.w - x), th = std::min(tile, in.h - y);
            ncnn::Mat m(tw + 2 * PAD, th + 2 * PAD, 3);
            if (m.empty()) { memory = true; return false; }
            for (int c = 0; c < 3; c++)
                for (int yy = 0; yy < m.h; yy++) {
                    float *r = m.channel(c).row(yy);
                    int sy = std::clamp(y + yy - PAD, 0, in.h - 1);
                    for (int xx = 0; xx < m.w; xx++) r[xx] = in.at(std::clamp(x + xx - PAD, 0, in.w - 1), sy)[c];
                }
            ncnn::Extractor ex = net->create_extractor();
            ncnn::Mat r;
            if (ex.input("data", m) || ex.extract("output", r) || r.empty()) {
                error = "The processor ran out of memory";
                memory = true;
                return false;
            }
            if (r.w != m.w * ms || r.h != m.h * ms || r.c != 3) { error = "Unexpected model output"; return false; }
            for (int c = 0; c < 3; c++)
                for (int yy = 0; yy < th * ms; yy++) {
                    const float *p = r.channel(c).row(yy + PAD * ms) + PAD * ms;
                    float *q = out.at(x * ms, y * ms + yy) + c;
                    for (int xx = 0; xx < tw * ms; xx++, q += 3) {
                        if (!std::isfinite(p[xx])) { error = "The GPU driver returned invalid numbers"; return false; }
                        *q = std::clamp(p[xx], 0.f, 1.f);
                    }
                }
        }
    return true;
}

bool Engine::run(const std::string &model, int ms, const Img &in, Img &out) {
    for (;;) {
        bool memory;
        if (tiles(model, ms, in, out, memory)) return true;
        if (!memory || tile <= 32) return false;
        tile /= 2;
    }
}

static std::pair<int, std::string> choose(const Models &m, int want) {
    for (auto &e : m) if (e.first >= want) return e;         // map is sorted
    return *m.rbegin();
}

bool Engine::ai(const Img &in, int scale, const Models &style, const Models &fast, Img &out) {
    auto [ms, model] = choose(style, scale);
    Img big;
    if (!run(model, ms, in, big)) return false;
    if (scale > 6) {                                         // one 4x pass is not enough detail
        auto [m2, second] = choose(fast, (scale + ms - 1) / ms);
        Img bigger;
        if (!run(second, m2, big, bigger)) return false;
        big = std::move(bigger);
    }
    out = resize(big, in.w * scale, in.h * scale, true);
    matchColour(out, in, scale);
    return true;
}

bool Engine::upscale(Rgba &t, int s, const Models &style, const Models &fast, Rgba &out) {
    out.w = t.w * s;
    out.h = t.h * s;
    out.d.resize((size_t)out.w * out.h * 4);
    bool flat = true;
    int lo = 255, hi = 0;
    for (size_t i = 0; i < t.d.size(); i += 4) {
        flat = flat && !memcmp(&t.d[i], &t.d[0], 4);
        lo = std::min(lo, (int)t.d[i + 3]);
        hi = std::max(hi, (int)t.d[i + 3]);
    }
    if (s == 1 || flat || style.empty()) {
        for (int y = 0; y < out.h; y++)
            for (int x = 0; x < out.w; x++)
                memcpy(&out.d[((size_t)y * out.w + x) * 4], &t.d[((size_t)(y / s) * t.w + x / s) * 4], 4);
        return true;
    }
    bool wy = tilesAlong(t, true), wx = tilesAlong(t, false);
    const bool split = stacked(t);                           // each colour is a picture of its own
    const Models &models = split || smallPicture(t, wy || wx) ? fast : style;
    std::vector<uint8_t> alpha((size_t)t.w * t.h);
    for (size_t i = 0; i < alpha.size(); i++) alpha[i] = t.d[i * 4 + 3];
    uint8_t hidden[3];
    bool grown = bleed(t, hidden);
    const int colours = split ? 3 : 1;                       // passes for the colours, then one for alpha
    for (int pass = 0; pass < colours + (lo == hi ? 0 : 1); pass++) {
        const bool part = pass == colours;
        Img in(t.w, t.h), big;
        for (size_t i = 0; i < alpha.size(); i++)
            for (int c = 0; c < 3; c++) in.d[i * 3 + c] = (part ? alpha[i] : t.d[i * 4 + (split ? pass : c)]) / 255.f;
        if (!ai(padTexture(in, wy, wx), s, models, fast, big)) return false;
        std::vector<uint8_t> least, most;                    // solid parts stay solid, empty parts empty
        if (part) alphaRange(alpha, t.w, t.h, least, most);
        for (int y = 0; y < out.h; y++)
            for (int x = 0; x < out.w; x++) {
                size_t i = (size_t)(y / s) * t.w + x / s;
                const float *p = big.at(x + PAD * s, y + PAD * s);
                uint8_t *q = &out.d[((size_t)y * out.w + x) * 4];
                if (part) q[3] = (uint8_t)std::clamp((int)std::lrint((p[0] + p[1] + p[2]) * 85.f), (int)least[i], (int)most[i]);
                else if (split) q[pass] = (uint8_t)std::clamp((int)std::lrint((p[0] + p[1] + p[2]) * 85.f), 0, 255);
                else for (int c = 0; c < 3; c++) q[c] = (uint8_t)std::clamp((int)std::lrint(p[c] * 255.f), 0, 255);
            }
    }
    if (lo == hi) for (size_t i = 3; i < out.d.size(); i += 4) out.d[i] = (uint8_t)lo;
    else if (grown) restoreHidden(out, hidden);
    return true;
}

bool Engine::bench(float &time, Img &out) {
    const char *model = "realesr-animevideov3-x4";
    Img in(64, 64);
    for (int y = 0; y < 64; y++)
        for (int x = 0; x < 64; x++) {
            float *p = in.at(x, y);
            p[0] = (std::sin(x / 5.f) + 1) / 2;
            p[1] = (std::cos(y / 7.f) + 1) / 2;
            p[2] = (float)((x / 8 + y / 8) % 2);
        }
    if (!run(model, 4, in, out)) return false;               // warm-up: shader compile
    auto t = std::chrono::steady_clock::now();
    for (int i = 0; i < 3; i++) if (!run(model, 4, in, out)) return false;
    time = std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t).count() / 3;
    return true;
}

bool Engine::init(AAssetManager *assets, int mode, const Driver *driver) {
    mgr = assets;
    const char *path = nullptr;
    if (driver && mode) {
#ifdef HAVE_ADRENOTOOLS
        void *lib = adrenotools_open_libvulkan(RTLD_NOW, ADRENOTOOLS_DRIVER_CUSTOM, driver->tmp.c_str(),
                driver->hooks.c_str(), driver->dir.c_str(), driver->name.c_str(), nullptr, nullptr);
        if (!lib || !vkshim_set(lib)) { error = "This phone could not load that driver"; return false; }
        path = "libvkshim.so";
#else
        error = "Custom drivers only work on Snapdragon (Adreno) phones";
        return false;
#endif
    }
    gpu = false;
    fp16 = true;
    float cpuMs = 0, best = 0;
    Img ref, img;
    if (!bench(cpuMs, ref)) return false;
    ms = cpuMs;
    device = "CPU";
    if (!mode) return true;

    std::string why = "No Vulkan GPU was found";
    if (ncnn::create_gpu_instance(path) == 0 && ncnn::get_gpu_count() > 0) {
        if (path && !vkshim_used()) { error = "The custom driver was not used by the system"; return false; }
        gpu = true;
        bool good16 = false;
        for (bool half : {true, false}) {
            fp16 = half;
            float time = 0;
            if (!bench(time, img)) { why = error; continue; }
            double d = 0;
            for (size_t i = 0; i < img.d.size(); i++) d += std::fabs(img.d[i] - ref.d[i]);
            if (d / img.d.size() >= 0.02) { why = "This GPU driver gives wrong pictures"; continue; }
            if (best == 0 || time < best) { best = time; good16 = half; }
        }
        fp16 = good16;
        error.clear();
    }
    if (best > 0 && (mode == 2 || best < cpuMs)) {
        auto &g = ncnn::get_gpu_info();
        std::string d = g.driver_name() ? g.driver_name() : "";
        device = std::string(g.device_name()) + (d.empty() ? "" : " (" + d + ")");
        ms = best;
        return true;
    }
    gpu = false;
    fp16 = true;
    if (mode == 2) { error = why; return false; }
    device = best > 0 ? "CPU (faster than the GPU here)" : "CPU (" + why + ")";
    return true;
}
