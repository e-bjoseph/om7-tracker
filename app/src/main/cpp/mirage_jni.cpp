// JNI bridge to the Cactus engine's Mirage vision model (cactus_load / cactus_describe).
#include <jni.h>
#include <string>
#include <vector>
#ifdef HAVE_CACTUS
#include "cactus.h"
#endif

#define FN(name) Java_com_lochan_omtracker_tracking_Mirage_##name

extern "C" {

JNIEXPORT jboolean JNICALL FN(nativeAvailable)(JNIEnv*, jclass) {
#ifdef HAVE_CACTUS
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jint JNICALL FN(nativeLoad)(JNIEnv* env, jclass, jbyteArray data, jint threads) {
#ifdef HAVE_CACTUS
    cactus_set_threads(threads);
    jsize n = env->GetArrayLength(data);
    jbyte* p = env->GetByteArrayElements(data, nullptr);
    int r = cactus_load(reinterpret_cast<const unsigned char*>(p), static_cast<uint64_t>(n));
    env->ReleaseByteArrayElements(data, p, JNI_ABORT);
    if (r < 0) return r;
    return (cactus_models() & 4) ? 0 : -100; // 4 = a Mirage vision model is loaded
#else
    return -1;
#endif
}

JNIEXPORT jstring JNICALL FN(nativeError)(JNIEnv* env, jclass) {
#ifdef HAVE_CACTUS
    const char* e = cactus_last_error();
    return env->NewStringUTF(e ? e : "");
#else
    return env->NewStringUTF("Mirage engine not built into this app");
#endif
}

JNIEXPORT jstring JNICALL FN(nativeDescribe)(JNIEnv* env, jclass, jbyteArray rgb, jint w, jint h, jstring options, jstring keywords) {
#ifdef HAVE_CACTUS
    const char* opt = options ? env->GetStringUTFChars(options, nullptr) : nullptr;
    const char* kw = keywords ? env->GetStringUTFChars(keywords, nullptr) : nullptr;
    jbyte* px = env->GetByteArrayElements(rgb, nullptr);
    std::vector<char> out(1 << 20);
    int r = cactus_describe(reinterpret_cast<const unsigned char*>(px), w, h, opt, nullptr, kw, out.data(), static_cast<int>(out.size()));
    env->ReleaseByteArrayElements(rgb, px, JNI_ABORT);
    if (opt) env->ReleaseStringUTFChars(options, opt);
    if (kw) env->ReleaseStringUTFChars(keywords, kw);
    if (r < 0) return nullptr;
    return env->NewStringUTF(out.data());
#else
    return nullptr;
#endif
}

}
