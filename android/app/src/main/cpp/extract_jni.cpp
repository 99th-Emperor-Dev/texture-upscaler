#include "extract.h"
#include <jni.h>
#include <string>

namespace {
struct Call { JNIEnv *env; jobject cb; jmethodID texture, progress; };

int onTexture(void *user, const char *name, int w, int h, const uint8_t *rgba) {
    auto &c = *(Call *)user;
    jbyteArray a = c.env->NewByteArray(w * h * 4);
    if (!a) return 0;                                     // the pending OutOfMemoryError reaches Kotlin
    c.env->SetByteArrayRegion(a, 0, w * h * 4, (const jbyte *)rgba);
    jstring n = c.env->NewStringUTF(name);
    jboolean go = c.env->CallBooleanMethod(c.cb, c.texture, n, w, h, a);
    bool threw = c.env->ExceptionCheck();
    c.env->DeleteLocalRef(n);
    c.env->DeleteLocalRef(a);
    return go && !threw;
}

int onProgress(void *user, int percent, int found) {
    auto &c = *(Call *)user;
    if (c.env->ExceptionCheck()) return 0;
    jboolean go = c.env->CallBooleanMethod(c.cb, c.progress, percent, found);
    return go && !c.env->ExceptionCheck();
}
}

extern "C" JNIEXPORT jint JNICALL
Java_com_textureupscaler_app_Native_extract(JNIEnv *env, jobject, jint fd, jobject cb) {
    jclass k = env->GetObjectClass(cb);
    Call c{env, cb, env->GetMethodID(k, "texture", "(Ljava/lang/String;II[B)Z"), env->GetMethodID(k, "progress", "(II)Z")};
    return tx_extract(("fd:" + std::to_string(fd)).c_str(), onTexture, onProgress, &c);
}

// error code, title id and name on three lines, a zero byte, then the 48x48 RGBA icon or nothing
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_textureupscaler_app_Native_gameInfo(JNIEnv *env, jobject, jint fd) {
    TxInfo i;
    int r = tx_info(("fd:" + std::to_string(fd)).c_str(), &i);
    std::string s = std::to_string(r) + "\n" + i.id + "\n" + i.name;
    s += '\0';
    if (i.hasIcon) s.append((const char *)i.icon, sizeof i.icon);
    jbyteArray a = env->NewByteArray((jsize)s.size());
    if (a) env->SetByteArrayRegion(a, 0, (jsize)s.size(), (const jbyte *)s.data());
    return a;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_textureupscaler_app_Native_extractError(JNIEnv *env, jobject, jint code) {
    return env->NewStringUTF(tx_error(code));
}
