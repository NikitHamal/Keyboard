#include "tlm_gguf.hpp"

#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
#include <string>
#include <vector>

#define TLM_GGUF_TAG "TlmGguf"
#define TLM_GGUF_LOGI(...) __android_log_print(ANDROID_LOG_INFO, TLM_GGUF_TAG, __VA_ARGS__)
#define TLM_GGUF_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TLM_GGUF_TAG, __VA_ARGS__)

namespace {

constexpr int kStatusOk = 0;
constexpr int kStatusCancelled = -1;
constexpr int kStatusError = -2;
constexpr jlong kEncCancelled = -1;
constexpr int kBeamMaxLen = 36;

template <typename T>
inline jlong ptrToJlong(T* ptr) {
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(ptr));
}

template <typename T>
inline T* jlongToPtr(jlong handle) {
    return reinterpret_cast<T*>(static_cast<uintptr_t>(handle));
}

struct GgufSeq2SeqHandle {
    tlm_gguf::Seq2SeqModel model;
    std::mutex mu;
};

struct GgufEncHandle {
    tlm_gguf::EncState state;
};

struct GgufCtxHandle {
    tlm_gguf::CtxModel model;
    std::mutex mu;
};

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_loadGgufModel(
    JNIEnv* env, jclass,
    jbyteArray bytesArr
) {
    if (bytesArr == nullptr) return 0;
    const jsize len = env->GetArrayLength(bytesArr);
    if (len <= 0) return 0;

    jbyte* raw = env->GetByteArrayElements(bytesArr, nullptr);
    if (raw == nullptr) return 0;

    auto* handle = new (std::nothrow) GgufSeq2SeqHandle();
    std::string err;
    bool ok = false;
    if (handle != nullptr) {
        ok = handle->model.load_from_buffer(
            reinterpret_cast<const uint8_t*>(raw),
            static_cast<size_t>(len),
            err
        );
    }
    env->ReleaseByteArrayElements(bytesArr, raw, JNI_ABORT);

    if (!ok) {
        TLM_GGUF_LOGE("Failed to load TLM Seq2Seq GGUF: %s", err.c_str());
        delete handle;
        return 0;
    }

    TLM_GGUF_LOGI(
        "Loaded TLM Seq2Seq GGUF: D=%d heads=%d enc=%d dec=%d ff=%d src=%d tgt=%d",
        handle->model.D,
        handle->model.heads,
        handle->model.n_enc,
        handle->model.n_dec,
        handle->model.ff_dim,
        handle->model.n_src,
        handle->model.n_tgt
    );
    return ptrToJlong(handle);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_freeGgufModel(JNIEnv*, jclass, jlong modelPtr) {
    delete jlongToPtr<GgufSeq2SeqHandle>(modelPtr);
}

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_nativeGgufEncode(
    JNIEnv* env, jclass,
    jlong modelPtr, jintArray srcIdsArr, jlong cancelFlagPtr, jlong expectedGen
) {
    auto* handle = jlongToPtr<GgufSeq2SeqHandle>(modelPtr);
    if (!handle || !srcIdsArr) return 0;
    const auto* cancelFlag = jlongToPtr<std::atomic<int64_t>>(cancelFlagPtr);
    const tlm_gguf::CancelToken cancel{cancelFlag, static_cast<int64_t>(expectedGen)};
    if (cancel.cancelled()) return kEncCancelled;

    const jsize sLen = env->GetArrayLength(srcIdsArr);
    if (sLen <= 0) return 0;

    int32_t stackBuf[64];
    std::vector<int32_t> heapBuf;
    int32_t* ids = (sLen <= 64) ? stackBuf : (heapBuf.resize(static_cast<size_t>(sLen)), heapBuf.data());
    static_assert(sizeof(jint) == sizeof(int32_t), "jint must be 32-bit");
    env->GetIntArrayRegion(srcIdsArr, 0, sLen, reinterpret_cast<jint*>(ids));

    auto* encHandle = new (std::nothrow) GgufEncHandle();
    if (!encHandle) return 0;

    bool cancelled = false;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        if (cancel.cancelled()) {
            delete encHandle;
            return kEncCancelled;
        }
        const tlm_gguf::EncState* cached = handle->model.encode_cached(ids, static_cast<int>(sLen), cancel, &cancelled);
        if (cached != nullptr && !cancelled) {
            encHandle->state = *cached;
        }
    }
    if (cancelled || cancel.cancelled()) {
        delete encHandle;
        return kEncCancelled;
    }
    return ptrToJlong(encHandle);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_freeGgufEnc(JNIEnv*, jclass, jlong encPtr) {
    if (encPtr == kEncCancelled) return;
    delete jlongToPtr<GgufEncHandle>(encPtr);
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_nativeGgufScore(
    JNIEnv* env, jclass,
    jlong modelPtr, jlong encPtr,
    jintArray flatTokensArr, jintArray offsetsArr, jfloatArray outScoresArr,
    jlong cancelFlagPtr, jlong expectedGen
) {
    auto* handle = jlongToPtr<GgufSeq2SeqHandle>(modelPtr);
    auto* enc = jlongToPtr<GgufEncHandle>(encPtr);
    if (!handle || !enc || encPtr == kEncCancelled ||
        !flatTokensArr || !offsetsArr || !outScoresArr) {
        return kStatusError;
    }

    const auto* cancelFlag = jlongToPtr<std::atomic<int64_t>>(cancelFlagPtr);
    const tlm_gguf::CancelToken cancel{cancelFlag, static_cast<int64_t>(expectedGen)};
    if (cancel.cancelled()) {
        return kStatusCancelled;
    }

    const jsize flatLen = env->GetArrayLength(flatTokensArr);
    const jsize offsetsLen = env->GetArrayLength(offsetsArr);
    const jsize nCands = env->GetArrayLength(outScoresArr);
    if (offsetsLen < nCands + 1) return kStatusError;
    if (nCands == 0) return kStatusOk;

    std::vector<int32_t> flat(static_cast<size_t>(std::max<jsize>(flatLen, 1)));
    std::vector<int32_t> offsets(static_cast<size_t>(nCands + 1));
    std::vector<float> out(static_cast<size_t>(nCands), -1e9f);

    if (flatLen > 0) {
        env->GetIntArrayRegion(flatTokensArr, 0, flatLen, reinterpret_cast<jint*>(flat.data()));
    }
    env->GetIntArrayRegion(offsetsArr, 0, nCands + 1, reinterpret_cast<jint*>(offsets.data()));

    bool completed = false;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        if (cancel.cancelled()) {
            return kStatusCancelled;
        }
        completed = handle->model.score_flat(
            enc->state,
            flat.data(),
            offsets.data(),
            static_cast<int>(nCands),
            out.data(),
            cancel
        );
    }

    if (!completed || cancel.cancelled()) {
        return kStatusCancelled;
    }
    env->SetFloatArrayRegion(outScoresArr, 0, nCands, out.data());
    return kStatusOk;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_nativeGgufBeam(
    JNIEnv* env, jclass,
    jlong modelPtr, jlong encPtr, jint k,
    jintArray outTokensArr, jfloatArray outScoresArr,
    jlong cancelFlagPtr, jlong expectedGen
) {
    auto* handle = jlongToPtr<GgufSeq2SeqHandle>(modelPtr);
    auto* enc = jlongToPtr<GgufEncHandle>(encPtr);
    if (!handle || !enc || encPtr == kEncCancelled || k <= 0 || !outTokensArr || !outScoresArr) {
        return kStatusError;
    }

    const auto* cancelFlag = jlongToPtr<std::atomic<int64_t>>(cancelFlagPtr);
    const tlm_gguf::CancelToken cancel{cancelFlag, static_cast<int64_t>(expectedGen)};
    if (cancel.cancelled()) {
        return kStatusCancelled;
    }

    const jsize tokLen = env->GetArrayLength(outTokensArr);
    const jsize scLen = env->GetArrayLength(outScoresArr);
    if (tokLen < k * kBeamMaxLen || scLen < k) {
        return kStatusError;
    }

    std::vector<tlm_gguf::BeamResult> results;
    bool cancelled = false;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        if (cancel.cancelled()) {
            return kStatusCancelled;
        }
        results = handle->model.beam(enc->state, static_cast<int>(k), 34, cancel, &cancelled);
    }

    if (cancelled || cancel.cancelled()) {
        return kStatusCancelled;
    }

    const int nOut = std::min<int>(static_cast<int>(results.size()), static_cast<int>(k));
    std::vector<int32_t> flatTok(static_cast<size_t>(k) * kBeamMaxLen, 0);
    std::vector<float> flatSc(static_cast<size_t>(k), -1e9f);
    int maxLen = 0;

    for (int b = 0; b < nOut; ++b) {
        flatSc[b] = results[b].score;
        const auto& ids = results[b].ids;
        const int copyLen = std::min<int>(static_cast<int>(ids.size()), kBeamMaxLen - 2);
        const size_t base = static_cast<size_t>(b) * kBeamMaxLen;
        flatTok[base] = 1;  // BOS marker matching TlmNet.kt (loop starts at i = 1)
        for (int i = 0; i < copyLen; ++i) {
            flatTok[base + 1 + i] = ids[i];
        }
        flatTok[base + 1 + copyLen] = 2;  // EOS marker matching TlmNet.kt
        if (copyLen + 2 > maxLen) maxLen = copyLen + 2;
    }

    env->SetIntArrayRegion(outTokensArr, 0, static_cast<jsize>(k) * kBeamMaxLen, reinterpret_cast<jint*>(flatTok.data()));
    env->SetFloatArrayRegion(outScoresArr, 0, k, flatSc.data());
    return static_cast<jint>(maxLen);
}

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_loadGgufCtx(
    JNIEnv* env, jclass,
    jbyteArray bytesArr
) {
    if (bytesArr == nullptr) return 0;
    const jsize len = env->GetArrayLength(bytesArr);
    if (len <= 0) return 0;

    jbyte* raw = env->GetByteArrayElements(bytesArr, nullptr);
    if (raw == nullptr) return 0;

    auto* handle = new (std::nothrow) GgufCtxHandle();
    std::string err;
    bool ok = false;
    if (handle != nullptr) {
        ok = handle->model.load_from_buffer(
            reinterpret_cast<const uint8_t*>(raw),
            static_cast<size_t>(len),
            err
        );
    }
    env->ReleaseByteArrayElements(bytesArr, raw, JNI_ABORT);

    if (!ok) {
        TLM_GGUF_LOGE("Failed to load TLM Ctx GGUF: %s", err.c_str());
        delete handle;
        return 0;
    }

    TLM_GGUF_LOGI(
        "Loaded TLM Ctx GGUF: D=%d heads=%d layers=%d ff=%d vocab=%d win=%d",
        handle->model.D,
        handle->model.heads,
        handle->model.n_layers,
        handle->model.ff_dim,
        handle->model.vocab_size,
        handle->model.win_len
    );
    return ptrToJlong(handle);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_freeGgufCtx(JNIEnv*, jclass, jlong ctxPtr) {
    delete jlongToPtr<GgufCtxHandle>(ctxPtr);
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_nativeGgufCtxScore(
    JNIEnv* env, jclass,
    jlong ctxPtr, jintArray winArr, jintArray candArr, jfloatArray outLogitsArr,
    jlong cancelFlagPtr, jlong expectedGen
) {
    auto* handle = jlongToPtr<GgufCtxHandle>(ctxPtr);
    if (!handle || !winArr || !candArr || !outLogitsArr) return kStatusError;

    const auto* cancelFlag = jlongToPtr<std::atomic<int64_t>>(cancelFlagPtr);
    const tlm_gguf::CancelToken cancel{cancelFlag, static_cast<int64_t>(expectedGen)};
    if (cancel.cancelled()) {
        return kStatusCancelled;
    }

    const jsize winLen = env->GetArrayLength(winArr);
    const jsize nCand = env->GetArrayLength(candArr);
    const jsize outLen = env->GetArrayLength(outLogitsArr);
    if (winLen < handle->model.win_len || nCand < 0 || outLen < nCand) {
        return kStatusError;
    }
    if (nCand == 0) return kStatusOk;

    int32_t winStack[32];
    int32_t candStack[64];
    float outStack[64];
    std::vector<int32_t> winHeap, candHeap;
    std::vector<float> outHeap;

    int32_t* win = (winLen <= 32) ? winStack : (winHeap.resize(static_cast<size_t>(winLen)), winHeap.data());
    int32_t* cand = (nCand <= 64) ? candStack : (candHeap.resize(static_cast<size_t>(nCand)), candHeap.data());
    float* out = (nCand <= 64) ? outStack : (outHeap.resize(static_cast<size_t>(nCand)), outHeap.data());

    env->GetIntArrayRegion(winArr, 0, winLen, reinterpret_cast<jint*>(win));
    env->GetIntArrayRegion(candArr, 0, nCand, reinterpret_cast<jint*>(cand));

    bool completed = false;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        if (cancel.cancelled()) {
            return kStatusCancelled;
        }
        completed = handle->model.score(win, cand, static_cast<int>(nCand), out, cancel);
    }

    if (!completed || cancel.cancelled()) {
        return kStatusCancelled;
    }
    env->SetFloatArrayRegion(outLogitsArr, 0, nCand, out);
    return kStatusOk;
}

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_allocCancelFlag(JNIEnv*, jclass) {
    auto* flag = new (std::nothrow) std::atomic<int64_t>(0);
    return ptrToJlong(flag);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_setCancelFlag(JNIEnv*, jclass, jlong flagPtr, jlong generation) {
    auto* flag = jlongToPtr<std::atomic<int64_t>>(flagPtr);
    if (flag != nullptr) {
        flag->store(static_cast<int64_t>(generation), std::memory_order_release);
    }
}

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_getCancelFlag(JNIEnv*, jclass, jlong flagPtr) {
    auto* flag = jlongToPtr<std::atomic<int64_t>>(flagPtr);
    if (flag == nullptr) return 0;
    return static_cast<jlong>(flag->load(std::memory_order_acquire));
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_freeCancelFlag(JNIEnv*, jclass, jlong flagPtr) {
    auto* flag = jlongToPtr<std::atomic<int64_t>>(flagPtr);
    delete flag;
}

}  // extern "C"
