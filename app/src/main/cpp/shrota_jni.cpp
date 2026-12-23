#include "shrota_gguf.hpp"

#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
#include <string>
#include <vector>

#define SHROTA_LOG_TAG "ShrotaGguf"
#define SHROTA_LOGI(...) __android_log_print(ANDROID_LOG_INFO, SHROTA_LOG_TAG, __VA_ARGS__)
#define SHROTA_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, SHROTA_LOG_TAG, __VA_ARGS__)

namespace {

template <typename T>
inline jlong ptrToJlong(T* ptr) {
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(ptr));
}

template <typename T>
inline T* jlongToPtr(jlong handle) {
    return reinterpret_cast<T*>(static_cast<uintptr_t>(handle));
}

struct ConformerHandle {
    shrota::ConformerModel model;
    std::mutex mu;
};

struct AedHandle {
    shrota::AedModel model;
    std::mutex mu;
};

int clampThreadCount(int requested) {
    int n = requested;
    if (n < 1) n = 1;
#if defined(__arm__) && !defined(__aarch64__)
    // 32-bit Android Go devices typically have 4 small cores and tight RAM/stack budgets.
    if (n > 2) n = 2;
#else
    if (n > 4) n = 4;
#endif
    return n;
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeLoadConformer(
    JNIEnv* env, jclass,
    jstring pathStr, jint numThreads
) {
    if (pathStr == nullptr) return 0;
    const char* cpath = env->GetStringUTFChars(pathStr, nullptr);
    if (cpath == nullptr) return 0;
    std::string path(cpath);
    env->ReleaseStringUTFChars(pathStr, cpath);

    shrota::GGUFFile gguf;
    std::string err;
    if (!gguf.load_file(path, err)) {
        SHROTA_LOGE("Failed to load Conformer GGUF %s: %s", path.c_str(), err.c_str());
        return 0;
    }

    auto* handle = new (std::nothrow) ConformerHandle();
    if (!handle) {
        SHROTA_LOGE("OOM allocating ConformerHandle");
        return 0;
    }

    if (!handle->model.load(std::move(gguf), err)) {
        SHROTA_LOGE("Failed to init ConformerModel from %s: %s", path.c_str(), err.c_str());
        delete handle;
        return 0;
    }

    const int threads = clampThreadCount(static_cast<int>(numThreads));
    handle->model.set_threads(threads);
    SHROTA_LOGI(
        "Loaded Shrota Conformer GGUF: d_model=%d layers=%d vocab=%d n_mels=%d chunk=%d threads=%d",
        handle->model.d_model,
        handle->model.n_layers,
        handle->model.vocab_size,
        handle->model.n_mels,
        handle->model.chunk_frames,
        threads
    );
    return ptrToJlong(handle);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeFreeConformer(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<ConformerHandle>(handlePtr);
    delete handle;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeConformerGetDModel(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<ConformerHandle>(handlePtr);
    return handle ? static_cast<jint>(handle->model.d_model) : 0;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeConformerGetVocabSize(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<ConformerHandle>(handlePtr);
    return handle ? static_cast<jint>(handle->model.vocab_size) : 0;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeConformerGetNMels(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<ConformerHandle>(handlePtr);
    return handle ? static_cast<jint>(handle->model.n_mels) : 0;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeConformerGetChunkFrames(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<ConformerHandle>(handlePtr);
    return handle ? static_cast<jint>(handle->model.chunk_frames) : 0;
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeConformerStreamReset(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<ConformerHandle>(handlePtr);
    if (!handle) return;
    std::lock_guard<std::mutex> lock(handle->mu);
    handle->model.stream_reset();
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeConformerStreamStep(
    JNIEnv* env, jclass,
    jlong handlePtr,
    jfloatArray featsArr,
    jint tMel,
    jfloatArray outLogpArr,
    jfloatArray outHiddenArr
) {
    auto* handle = jlongToPtr<ConformerHandle>(handlePtr);
    if (!handle || !featsArr || !outLogpArr || tMel <= 0 || (tMel % 4) != 0) {
        return -1;
    }

    const int nMels = handle->model.n_mels;
    const int vocab = handle->model.vocab_size;
    const int dModel = handle->model.d_model;
    const int expectedC = static_cast<int>(tMel) / 4;

    const jsize featLen = env->GetArrayLength(featsArr);
    const jsize logpLen = env->GetArrayLength(outLogpArr);
    if (featLen < static_cast<jsize>(tMel) * nMels || logpLen < static_cast<jsize>(expectedC) * vocab) {
        return -1;
    }

    const bool wantHidden = (outHiddenArr != nullptr);
    if (wantHidden && env->GetArrayLength(outHiddenArr) < static_cast<jsize>(expectedC) * dModel) {
        return -1;
    }

    std::vector<float> feats(static_cast<size_t>(tMel) * nMels);
    env->GetFloatArrayRegion(featsArr, 0, static_cast<jsize>(feats.size()), feats.data());

    std::vector<float> outLogp(static_cast<size_t>(expectedC) * vocab);
    std::vector<float> outHidden;
    if (wantHidden) {
        outHidden.resize(static_cast<size_t>(expectedC) * dModel);
    }

    int outFrames = -1;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        outFrames = handle->model.stream_step(
            feats.data(),
            static_cast<int>(tMel),
            outLogp.data(),
            wantHidden ? outHidden.data() : nullptr
        );
    }

    if (outFrames > 0) {
        env->SetFloatArrayRegion(
            outLogpArr, 0, static_cast<jsize>(outFrames) * vocab, outLogp.data()
        );
        if (wantHidden) {
            env->SetFloatArrayRegion(
                outHiddenArr, 0, static_cast<jsize>(outFrames) * dModel, outHidden.data()
            );
        }
    }
    return static_cast<jint>(outFrames);
}

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeLoadAed(
    JNIEnv* env, jclass,
    jstring pathStr, jint numThreads
) {
    if (pathStr == nullptr) return 0;
    const char* cpath = env->GetStringUTFChars(pathStr, nullptr);
    if (cpath == nullptr) return 0;
    std::string path(cpath);
    env->ReleaseStringUTFChars(pathStr, cpath);

    shrota::GGUFFile gguf;
    std::string err;
    if (!gguf.load_file(path, err)) {
        SHROTA_LOGE("Failed to load AED GGUF %s: %s", path.c_str(), err.c_str());
        return 0;
    }

    auto* handle = new (std::nothrow) AedHandle();
    if (!handle) {
        SHROTA_LOGE("OOM allocating AedHandle");
        return 0;
    }

    if (!handle->model.load(std::move(gguf), err)) {
        SHROTA_LOGE("Failed to init AedModel from %s: %s", path.c_str(), err.c_str());
        delete handle;
        return 0;
    }

    const int threads = clampThreadCount(static_cast<int>(numThreads));
    handle->model.set_threads(threads);
    SHROTA_LOGI(
        "Loaded Shrota AED GGUF: d_model=%d layers=%d vocab=%d max_len=%d threads=%d",
        handle->model.d_model,
        handle->model.n_layers,
        handle->model.vocab_size,
        handle->model.max_len,
        threads
    );
    return ptrToJlong(handle);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeFreeAed(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<AedHandle>(handlePtr);
    delete handle;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeAedGetBosId(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<AedHandle>(handlePtr);
    return handle ? static_cast<jint>(handle->model.bos_id) : 0;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeAedGetEosId(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<AedHandle>(handlePtr);
    return handle ? static_cast<jint>(handle->model.eos_id) : 0;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeAedGetPadId(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<AedHandle>(handlePtr);
    return handle ? static_cast<jint>(handle->model.pad_id) : 0;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeAedGetMaxLen(
    JNIEnv*, jclass, jlong handlePtr
) {
    auto* handle = jlongToPtr<AedHandle>(handlePtr);
    return handle ? static_cast<jint>(handle->model.max_len) : 0;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_asr_ShrotaGgufNative_nativeAedScore(
    JNIEnv* env, jclass,
    jlong handlePtr,
    jfloatArray encHiddenArr,
    jint tEnc,
    jintArray ysInArr,
    jfloatArray ysMaskArr,
    jint n,
    jint s,
    jfloatArray outScoresArr
) {
    auto* handle = jlongToPtr<AedHandle>(handlePtr);
    if (!handle || !encHiddenArr || !ysInArr || !ysMaskArr || !outScoresArr) return -1;
    if (tEnc <= 0 || n <= 0 || s <= 0) return -1;

    const int dModel = handle->model.d_model;
    const size_t encElems = static_cast<size_t>(tEnc) * dModel;
    const size_t ysElems = static_cast<size_t>(n) * s;
    if (env->GetArrayLength(encHiddenArr) < static_cast<jsize>(encElems) ||
        env->GetArrayLength(ysInArr) < static_cast<jsize>(ysElems) ||
        env->GetArrayLength(ysMaskArr) < static_cast<jsize>(ysElems) ||
        env->GetArrayLength(outScoresArr) < n) {
        return -1;
    }

    std::vector<float> encHidden(encElems);
    std::vector<int32_t> ysIn(ysElems);
    std::vector<float> ysMask(ysElems);
    std::vector<float> outScores(static_cast<size_t>(n), 0.0f);

    env->GetFloatArrayRegion(encHiddenArr, 0, static_cast<jsize>(encElems), encHidden.data());
    static_assert(sizeof(jint) == sizeof(int32_t), "jint must be 32-bit");
    env->GetIntArrayRegion(ysInArr, 0, static_cast<jsize>(ysElems), reinterpret_cast<jint*>(ysIn.data()));
    env->GetFloatArrayRegion(ysMaskArr, 0, static_cast<jsize>(ysElems), ysMask.data());

    int rc = -1;
    {
        std::lock_guard<std::mutex> lock(handle->mu);
        rc = handle->model.score_hypotheses(
            encHidden.data(),
            static_cast<int>(tEnc),
            ysIn.data(),
            ysMask.data(),
            static_cast<int>(n),
            static_cast<int>(s),
            outScores.data()
        );
    }

    if (rc == 0) {
        env->SetFloatArrayRegion(outScoresArr, 0, n, outScores.data());
    }
    return static_cast<jint>(rc);
}

}  // extern "C"
