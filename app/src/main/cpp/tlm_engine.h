#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <pthread.h>
#include <vector>

namespace tlm {

constexpr int kStatusOk = 0;
constexpr int kStatusCancelled = -1;
constexpr int kStatusError = -2;

constexpr int kBeamMaxSteps = 34;
constexpr int kBeamMaxLen = 36;

struct LinWeights {
    const float* w = nullptr;
    const float* b = nullptr;
    int nOut = 0;
    int nIn = 0;
};

struct NormWeights {
    const float* g = nullptr;
    const float* b = nullptr;
    int n = 0;
};

struct EncLayer {
    NormWeights n1;
    LinWeights q, k, v, o;
    NormWeights n2;
    LinWeights fa, fb;
};

struct DecLayer {
    NormWeights n1;
    LinWeights sq, sk, sv, so;
    NormWeights n2;
    LinWeights cq, ck, cv, co;
    NormWeights n3;
    LinWeights fa, fb;
};

struct TlmEnc {
    int srcLen = 0;
    int nDec = 0;
    int d = 0;
    // Contiguous crossK[nDec * srcLen * d] and crossV[nDec * srcLen * d], 32-byte aligned.
    float* crossK = nullptr;
    float* crossV = nullptr;

    ~TlmEnc();

    const float* layerK(int layer) const {
        return crossK + static_cast<size_t>(layer) * srcLen * d;
    }
    const float* layerV(int layer) const {
        return crossV + static_cast<size_t>(layer) * srcLen * d;
    }
    float* layerK(int layer) {
        return crossK + static_cast<size_t>(layer) * srcLen * d;
    }
    float* layerV(int layer) {
        return crossV + static_cast<size_t>(layer) * srcLen * d;
    }
};

struct DecCache {
    int layers = 0;
    int positions = 0;
    int d = 0;
    std::vector<float> k;
    std::vector<float> v;

    void init(int nLayers, int maxPos, int dim);
    void copyFrom(const DecCache& other, int upTo);

    float* layerK(int layer) { return k.data() + static_cast<size_t>(layer) * positions * d; }
    float* layerV(int layer) { return v.data() + static_cast<size_t>(layer) * positions * d; }
    const float* layerK(int layer) const { return k.data() + static_cast<size_t>(layer) * positions * d; }
    const float* layerV(int layer) const { return v.data() + static_cast<size_t>(layer) * positions * d; }
};

struct WorkerScr {
    std::vector<float> x, y, q, a, tmp, ff, sc;
    DecCache dec;
    std::vector<float> lp;       // [maxPos * nTgt]
    std::vector<int> consumed;   // [maxPos]
    int consumedLen = 0;

    void init(int d, int ffDim, int nDec, int maxPos, int nTgt, int scLen);
};

class TlmEngine {
public:
    static TlmEngine* create(
        const uint8_t* bytes, size_t byteLen,
        int d, int heads, int nEnc, int nDec, int nTgt, int maxHelpers
    );

    ~TlmEngine();

    TlmEngine(const TlmEngine&) = delete;
    TlmEngine& operator=(const TlmEngine&) = delete;

    // Returns status (kStatusOk / kStatusCancelled / kStatusError); on kStatusOk, *outEnc is populated.
    int encode(
        const int* srcIds, int srcLen,
        const std::atomic<int64_t>* cancelFlag, int64_t expectedGen,
        TlmEnc** outEnc
    );

    // Runs prefix-sorted parallel teacher-forced scoring. Returns kStatusOk / kStatusCancelled / kStatusError.
    int score(
        const TlmEnc* enc,
        const int* flatTokens, int flatLen,
        const int* offsets, int nCands,
        float* outScores,
        const std::atomic<int64_t>* cancelFlag, int64_t expectedGen
    );

    // Runs beam search of width k. Returns len (>= 1) on success, kStatusCancelled (-1) or kStatusError (-2).
    int beam(
        const TlmEnc* enc, int k,
        int* outTokens, float* outScores,
        const std::atomic<int64_t>* cancelFlag, int64_t expectedGen
    );

private:
    TlmEngine() = default;

    static inline bool isCancelled(const std::atomic<int64_t>* flag, int64_t expectedGen) {
        return flag != nullptr && flag->load(std::memory_order_relaxed) != expectedGen;
    }

    void step(const TlmEnc* enc, DecCache& st, int token, int pos, WorkerScr& r, float* outLogProbs) const;

    int scoreChunk(
        const TlmEnc* enc,
        const int* order, int from, int to,
        const int* flatTokens, const int* offsets,
        float* outScores, WorkerScr& r,
        const std::atomic<int64_t>* cancelFlag, int64_t expectedGen
    ) const;

    void startPool(int numHelpers);
    void stopPool();
    static void* workerEntry(void* arg);
    void workerLoop(int workerIdx);

    // Model dimensions
    int d_ = 0;
    int heads_ = 0;
    int nEnc_ = 0;
    int nDec_ = 0;
    int nTgt_ = 0;
    int nSrc_ = 0;
    int maxSrcPos_ = 0;
    int maxPos_ = 0;
    int ffDim_ = 0;
    float sqrtD_ = 0.0f;

    // Single 32-byte aligned weight slab owning all model floats
    float* weightSlab_ = nullptr;

    const float* se_ = nullptr;
    const float* sp_ = nullptr;
    const float* te_ = nullptr;
    const float* tp_ = nullptr;
    NormWeights ne_;
    NormWeights nd_;
    LinWeights outL_;
    std::vector<EncLayer> enc_;
    std::vector<DecLayer> dec_;

    // Reusable encode scratch
    std::vector<float> encX_, encY_, encQ_, encK_, encV_, encA_, encMem_, encTmp_, encFf_, encSc_;

    // Scoring worker contexts (index 0 = caller thread, 1..helpers_ = worker threads)
    int helpers_ = 0;
    std::vector<WorkerScr> scrs_;

    // Reusable beam search scratch
    int beamK_ = 0;
    std::vector<DecCache> beamStatesA_;
    std::vector<DecCache> beamStatesB_;
    std::vector<int> beamYs_;
    std::vector<int> beamYsNext_;
    std::vector<float> beamSc_;
    std::vector<float> beamNewSc_;
    std::vector<uint8_t> beamFin_;
    std::vector<uint8_t> beamNewFin_;
    std::vector<float> beamCScore_;
    std::vector<int> beamCB_;
    std::vector<int> beamCV_;
    std::vector<uint8_t> beamPicked_;
    std::vector<float> beamLp_;
    std::vector<int> beamTopB_;
    std::vector<int> beamTopV_;
    std::vector<float> beamTopS_;

    // Reusable sort order scratch for score()
    std::vector<int> scoreOrder_;

    // Persistent pthread worker pool
    struct WorkerArg {
        TlmEngine* engine;
        int index;
    };
    struct ScoreJob {
        const TlmEnc* enc = nullptr;
        const int* order = nullptr;
        const int* flatTokens = nullptr;
        const int* offsets = nullptr;
        float* outScores = nullptr;
        const std::atomic<int64_t>* cancelFlag = nullptr;
        int64_t expectedGen = 0;
        int chunks = 0;
        int bounds[17] = {};
        std::atomic<int> cancelled{0};
    };

    std::vector<pthread_t> threads_;
    std::vector<WorkerArg> workerArgs_;
    pthread_mutex_t poolMu_ = PTHREAD_MUTEX_INITIALIZER;
    pthread_cond_t poolWorkCv_ = PTHREAD_COND_INITIALIZER;
    pthread_cond_t poolDoneCv_ = PTHREAD_COND_INITIALIZER;
    bool poolStarted_ = false;
    bool poolShutdown_ = false;
    uint64_t jobGen_ = 0;
    int pendingWorkers_ = 0;
    ScoreJob activeJob_;
};

}  // namespace tlm
