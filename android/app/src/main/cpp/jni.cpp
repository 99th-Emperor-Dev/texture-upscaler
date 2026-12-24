#include "engine.h"
#include <algorithm>
#include <android/asset_manager_jni.h>
#include <jni.h>

static Engine engine;
#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_textureupscaler_app_Native_##name

static std::string str(JNIEnv *e, jstring s) {
    if (!s) return {};
    const char *c = e->GetStringUTFChars(s, nullptr);
    std::string r = c;
    e->ReleaseStringUTFChars(s, c);
    return r;
}
static jbyteArray bytes(JNIEnv *e, const uint8_t *p, size_t n) {
    jbyteArray a = e->NewByteArray((jsize)n);
    if (a) e->SetByteArrayRegion(a, 0, (jsize)n, (const jbyte *)p);
    return a;
}
static Models models(JNIEnv *e, jintArray k, jobjectArray v) {
    Models m;
    jint *keys = e->GetIntArrayElements(k, nullptr);
    for (int i = 0; i < e->GetArrayLength(k); i++) {
        auto s = (jstring)e->GetObjectArrayElement(v, i);
        m[keys[i]] = str(e, s);
        e->DeleteLocalRef(s);
    }
    e->ReleaseIntArrayElements(k, keys, JNI_ABORT);
    return m;
}

FN(jboolean, init)(JNIEnv *e, jobject, jobject assets, jint mode, jstring dir, jstring name, jstring hooks, jstring tmp) {
    static jobject keep = e->NewGlobalRef(assets);
    Driver d{str(e, dir), str(e, name), str(e, hooks), str(e, tmp)};
    return engine.init(AAssetManager_fromJava(e, keep), mode, dir ? &d : nullptr);
}
FN(jstring, error)(JNIEnv *e, jobject) { return e->NewStringUTF(engine.error.c_str()); }
FN(jstring, device)(JNIEnv *e, jobject) { return e->NewStringUTF(engine.device.c_str()); }
FN(jfloat, speed)(JNIEnv *, jobject) { return engine.ms; }
FN(void, cancel)(JNIEnv *, jobject, jboolean on) { engine.cancel = on; }

FN(jlong, upscale)(JNIEnv *e, jobject, jbyteArray rgba, jint w, jint h, jint scale, jintArray sk, jobjectArray sv,
                   jintArray fk, jobjectArray fv) {
    Rgba in{w, h, std::vector<uint8_t>((size_t)w * h * 4)};
    e->GetByteArrayRegion(rgba, 0, (jsize)in.d.size(), (jbyte *)in.d.data());
    auto *out = new Rgba();
    if (!engine.upscale(in, scale, models(e, sk, sv), models(e, fk, fv), *out)) { delete out; return 0; }
    return (jlong)out;
}
FN(jbyteArray, encode)(JNIEnv *e, jobject, jlong p, jint format, jboolean alpha, jboolean small) {
    auto &t = *(Rgba *)p;
    if (format == 3) return bytes(e, t.d.data(), t.d.size());
    auto o = format == 0 ? encodePng(t, alpha, small) : format == 1 ? encodeTga(t, alpha) : encodeBmp(t, alpha);
    return bytes(e, o.data(), o.size());
}
// Small preview, averaged down to fit in side x side. Returns w, h, then ARGB pixels.
FN(jintArray, thumb)(JNIEnv *e, jobject, jlong p, jint side) {
    auto &t = *(Rgba *)p;
    int k = std::max(1, (std::max(t.w, t.h) + side - 1) / side), w = std::max(1, t.w / k), h = std::max(1, t.h / k);
    std::vector<jint> o = {w, h};
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            int s[4] = {0, 0, 0, 0}, n = 0;
            for (int yy = y * k; yy < std::min(t.h, (y + 1) * k); yy++)
                for (int xx = x * k; xx < std::min(t.w, (x + 1) * k); xx++, n++)
                    for (int c = 0; c < 4; c++) s[c] += t.d[((size_t)yy * t.w + xx) * 4 + c];
            o.push_back((jint)((uint32_t)(s[3] / n) << 24 | (s[0] / n) << 16 | (s[1] / n) << 8 | (s[2] / n)));
        }
    jintArray a = e->NewIntArray((jsize)o.size());
    e->SetIntArrayRegion(a, 0, (jsize)o.size(), o.data());
    return a;
}
FN(void, free)(JNIEnv *, jobject, jlong p) { delete (Rgba *)p; }
