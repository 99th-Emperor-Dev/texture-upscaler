#pragma once
#include "image.h"
#include <android/asset_manager.h>
#include <atomic>
#include <map>
#include <memory>
#include <net.h>

struct Driver { std::string dir, name, hooks, tmp; };        // dir ends with '/'
using Models = std::map<int, std::string>;                   // scale -> model file name

class Engine {
public:
    std::string error, device;
    float ms = 0;
    std::atomic<bool> cancel{false};

    // mode: 0 = CPU, 1 = GPU if it is faster and correct, 2 = GPU or fail
    bool init(AAssetManager *assets, int mode, const Driver *driver);
    bool upscale(Rgba &src, int scale, const Models &style, const Models &fast, Rgba &out);

private:
    struct Net { ncnn::Net net; };
    AAssetManager *mgr = nullptr;
    bool gpu = false, fp16 = true;
    int tile = 128;
    std::map<std::string, std::unique_ptr<Net>> nets;

    ncnn::Net *load(const std::string &model);
    bool run(const std::string &model, int ms, const Img &in, Img &out);
    bool tiles(const std::string &model, int ms, const Img &in, Img &out, bool &memory);
    bool ai(const Img &in, int scale, const Models &style, const Models &fast, Img &out);
    bool bench(float &time, Img &out);
};
