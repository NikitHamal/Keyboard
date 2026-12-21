#include "tlm_kernels.h"

#include <jni.h>
#include <cstdint>
#include <cstdlib>
#include <vector>

extern "C" {

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_allocFloats(JNIEnv* env, jclass, jfloatArray arr) {
    const jsize n = env->GetArrayLength(arr);
    void* ptr = nullptr;
    const size_t bytes = static_cast<size_t>(n > 0 ? n : 1) * sizeof(float);
    if (posix_memalign(&ptr, 32, bytes) != 0 || ptr == nullptr) {
        return 0;
    }
    if (n > 0) {
        env->GetFloatArrayRegion(arr, 0, n, static_cast<jfloat*>(ptr));
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(ptr));
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_mv(
    JNIEnv* env, jclass, jlong wPtr, jlong bPtr,
    jfloatArray xArr, jint xo, jfloatArray yArr, jint yo, jint nOut, jint nIn
) {
    const float* w = reinterpret_cast<const float*>(static_cast<uintptr_t>(wPtr));
    const float* b = reinterpret_cast<const float*>(static_cast<uintptr_t>(bPtr));
    float xStack[2048];
    float yStack[2048];
    std::vector<float> xHeap, yHeap;
    float* x = xStack;
    float* y = yStack;
    if (nIn > 2048) { xHeap.resize(static_cast<size_t>(nIn)); x = xHeap.data(); }
    if (nOut > 2048) { yHeap.resize(static_cast<size_t>(nOut)); y = yHeap.data(); }
    env->GetFloatArrayRegion(xArr, xo, nIn, x);
    tlm::matvec_f32(w, b, x, y, nOut, nIn);
    env->SetFloatArrayRegion(yArr, yo, nOut, y);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_lnorm(
    JNIEnv* env, jclass, jlong gPtr, jlong bPtr,
    jfloatArray xArr, jint xo, jfloatArray yArr, jint yo, jint n
) {
    const float* g = reinterpret_cast<const float*>(static_cast<uintptr_t>(gPtr));
    const float* b = reinterpret_cast<const float*>(static_cast<uintptr_t>(bPtr));
    float xStack[1024];
    float yStack[1024];
    std::vector<float> xHeap, yHeap;
    float* x = xStack;
    float* y = yStack;
    if (n > 1024) {
        xHeap.resize(static_cast<size_t>(n));
        x = xHeap.data();
        yHeap.resize(static_cast<size_t>(n));
        y = yHeap.data();
    }
    env->GetFloatArrayRegion(xArr, xo, n, x);
    tlm::lnorm_f32(g, b, x, y, n);
    env->SetFloatArrayRegion(yArr, yo, n, y);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_attend(
    JNIEnv* env, jclass,
    jfloatArray qArr, jint qo, jfloatArray kArr, jfloatArray vArr, jint n,
    jfloatArray outArr, jint oo, jint heads, jint d, jfloatArray /*scArr*/, jbooleanArray skipArr
) {
    const int kdLen = n * d;
    float qStack[1024], outStack[1024], scStack[256];
    uint8_t skipStack[256];
    float kvStack[16384];
    std::vector<float> qHeap, outHeap, scHeap, kHeap, vHeap;
    std::vector<uint8_t> skipHeap;

    float* q = (d <= 1024) ? qStack : (qHeap.resize(static_cast<size_t>(d)), qHeap.data());
    float* out = (d <= 1024) ? outStack : (outHeap.resize(static_cast<size_t>(d)), outHeap.data());
    float* sc = (n <= 256) ? scStack : (scHeap.resize(static_cast<size_t>(n)), scHeap.data());

    float* k = nullptr;
    float* v = nullptr;
    if (kdLen <= 8192) {
        k = kvStack;
        v = kvStack + 8192;
    } else {
        kHeap.resize(static_cast<size_t>(kdLen));
        vHeap.resize(static_cast<size_t>(kdLen));
        k = kHeap.data();
        v = vHeap.data();
    }

    env->GetFloatArrayRegion(qArr, qo, d, q);
    env->GetFloatArrayRegion(kArr, 0, kdLen, k);
    env->GetFloatArrayRegion(vArr, 0, kdLen, v);

    uint8_t* skip = nullptr;
    if (skipArr != nullptr) {
        skip = (n <= 256) ? skipStack : (skipHeap.resize(static_cast<size_t>(n)), skipHeap.data());
        env->GetBooleanArrayRegion(skipArr, 0, n, skip);
    }

    tlm::attend_f32(q, k, v, n, out, heads, d, sc, skip);
    env->SetFloatArrayRegion(outArr, oo, d, out);
}

}  // extern "C"
