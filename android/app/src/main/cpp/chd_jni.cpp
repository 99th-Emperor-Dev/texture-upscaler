#include <libchdr/chd.h>
#include <algorithm>
#include <cstdio>
#include <jni.h>
#include <unistd.h>
#include <vector>

namespace {
struct Disc {
    FILE *file = nullptr;
    chd_file *chd = nullptr;
    std::vector<uint8_t> hunk;
    uint32_t held = ~0u;
    ~Disc() { if (chd) chd_close(chd); if (file) fclose(file); }
};
}

/** Opens a CHD disc image. Returns 0 when it cannot be read. */
extern "C" JNIEXPORT jlong JNICALL
Java_com_textureupscaler_app_Native_chdOpen(JNIEnv *, jobject, jint fd) {
    auto *d = new Disc;
    int own = dup(fd);
    d->file = own < 0 ? nullptr : fdopen(own, "rb");
    if (!d->file && own >= 0) close(own);
    if (!d->file || chd_open_file(d->file, CHD_OPEN_READ, nullptr, &d->chd) != CHDERR_NONE) {
        d->chd = nullptr;
        delete d;
        return 0;
    }
    d->hunk.resize(chd_get_header(d->chd)->hunkbytes);
    return (jlong)d;
}

/** 2448 for CDs (a raw sector and its subcode), 2048 for DVDs and UMDs. */
extern "C" JNIEXPORT jint JNICALL
Java_com_textureupscaler_app_Native_chdUnit(JNIEnv *, jobject, jlong h) {
    return (jint)chd_get_header(((Disc *)h)->chd)->unitbytes;
}

/** Bytes that do not exist come back as zeros. */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_textureupscaler_app_Native_chdRead(JNIEnv *env, jobject, jlong h, jlong at, jint n) {
    auto &d = *(Disc *)h;
    const chd_header *hd = chd_get_header(d.chd);
    jbyteArray out = env->NewByteArray(n);
    if (!out || at < 0) return out;
    for (jint done = 0; done < n;) {
        uint64_t pos = (uint64_t)at + done;
        if (pos >= hd->logicalbytes) break;
        auto k = (uint32_t)(pos / hd->hunkbytes), from = (uint32_t)(pos % hd->hunkbytes);
        if (d.held != k) {
            d.held = ~0u;
            if (chd_read(d.chd, k, d.hunk.data()) != CHDERR_NONE) break;
            d.held = k;
        }
        jint part = std::min<jint>(n - done, (jint)(hd->hunkbytes - from));
        env->SetByteArrayRegion(out, done, part, (const jbyte *)&d.hunk[from]);
        done += part;
    }
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_com_textureupscaler_app_Native_chdClose(JNIEnv *, jobject, jlong h) { delete (Disc *)h; }
