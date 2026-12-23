#include "tlm_engine.h"
#include "tlm_kernels.h"

#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <new>
#include <string>
#include <unistd.h>
#include <unordered_map>

#if defined(__ANDROID__) || defined(__linux__)
#include <sys/resource.h>
#endif

namespace tlm {

namespace {

constexpr int kParallelMin = 10;
constexpr int kMinPerChunk = 5;
constexpr int kMaxTotalThreads = 16;

void* aligned_alloc_32(size_t bytes) {
    void* ptr = nullptr;
    const size_t allocBytes = (bytes > 0) ? bytes : 32;
    if (posix_memalign(&ptr, 32, allocBytes) != 0) {
        return nullptr;
    }
    return ptr;
}

inline size_t round_up_8(size_t n) {
    return (n + 7u) & ~static_cast<size_t>(7u);
}

struct ParsedTensor {
    int nd = 0;
    int dims[4] = {0, 0, 0, 0};
    size_t count = 0;
    uint8_t kind = 0;
    size_t dataOffset = 0;
    size_t slabOffset = 0;
};

struct ByteReader {
    const uint8_t* data;
    size_t len;
    size_t pos = 0;

    bool has(size_t n) const { return n <= len && pos <= len - n; }

    bool readU8(uint8_t& out) {
        if (!has(1)) return false;
        out = data[pos++];
        return true;
    }

    bool readU16LE(uint16_t& out) {
        if (!has(2)) return false;
        out = static_cast<uint16_t>(data[pos]) | (static_cast<uint16_t>(data[pos + 1]) << 8);
        pos += 2;
        return true;
    }

    bool readI32LE(int32_t& out) {
        if (!has(4)) return false;
        uint32_t v = static_cast<uint32_t>(data[pos]) |
                     (static_cast<uint32_t>(data[pos + 1]) << 8) |
                     (static_cast<uint32_t>(data[pos + 2]) << 16) |
                     (static_cast<uint32_t>(data[pos + 3]) << 24);
        pos += 4;
        std::memcpy(&out, &v, 4);
        return true;
    }

    bool readF32LE(float& out) {
        int32_t bits = 0;
        if (!readI32LE(bits)) return false;
        std::memcpy(&out, &bits, 4);
        return true;
    }

    bool skip(size_t n) {
        if (!has(n)) return false;
        pos += n;
        return true;
    }
};

}  // namespace

TlmEnc::~TlmEnc() {
    if (crossK != nullptr) {
        std::free(crossK);
        crossK = nullptr;
    }
    if (crossV != nullptr) {
        std::free(crossV);
        crossV = nullptr;
    }
}

void DecCache::init(int nLayers, int maxPos, int dim) {
    layers = nLayers;
    positions = maxPos;
    d = dim;
    const size_t total = static_cast<size_t>(nLayers) * maxPos * dim;
    k.assign(total, 0.0f);
    v.assign(total, 0.0f);
}

void DecCache::copyFrom(const DecCache& other, int upTo) {
    const size_t elems = static_cast<size_t>(upTo) * d;
    if (elems == 0) return;
    const size_t bytes = elems * sizeof(float);
    for (int l = 0; l < layers; ++l) {
        std::memcpy(layerK(l), other.layerK(l), bytes);
        std::memcpy(layerV(l), other.layerV(l), bytes);
    }
}

void WorkerScr::init(int d, int ffDim, int nDec, int maxPos, int nTgt, int scLen) {
    x.assign(static_cast<size_t>(d), 0.0f);
    y.assign(static_cast<size_t>(d), 0.0f);
    q.assign(static_cast<size_t>(d), 0.0f);
    a.assign(static_cast<size_t>(d), 0.0f);
    tmp.assign(static_cast<size_t>(d), 0.0f);
    ff.assign(static_cast<size_t>(ffDim), 0.0f);
    sc.assign(static_cast<size_t>(scLen), 0.0f);
    dec.init(nDec, maxPos, d);
    lp.assign(static_cast<size_t>(maxPos) * nTgt, 0.0f);
    consumed.assign(static_cast<size_t>(maxPos), 0);
    consumedLen = 0;
}

TlmEngine* TlmEngine::create(
    const uint8_t* bytes, size_t byteLen,
    int d, int heads, int nEnc, int nDec, int nTgt, int maxHelpers
) {
    if (bytes == nullptr || byteLen < 8 || d <= 0 || heads <= 0 || (d % heads) != 0 ||
        nEnc <= 0 || nDec <= 0 || nTgt <= 0) {
        return nullptr;
    }

    ByteReader r{bytes, byteLen, 0};
    if (bytes[0] != 'T' || bytes[1] != 'L' || bytes[2] != 'W' || bytes[3] != '1') {
        return nullptr;
    }
    r.pos = 4;

    int32_t nTensors = 0;
    if (!r.readI32LE(nTensors) || nTensors <= 0) {
        return nullptr;
    }

    std::unordered_map<std::string, ParsedTensor> meta;
    meta.reserve(static_cast<size_t>(nTensors));
    size_t totalSlabFloats = 0;

    for (int32_t ti = 0; ti < nTensors; ++ti) {
        uint16_t nameLen = 0;
        if (!r.readU16LE(nameLen) || !r.has(nameLen)) {
            return nullptr;
        }
        std::string name(reinterpret_cast<const char*>(r.data + r.pos), nameLen);
        r.pos += nameLen;

        ParsedTensor pt;
        uint8_t ndU8 = 0;
        if (!r.readU8(pt.kind) || !r.readU8(ndU8) || ndU8 == 0 || ndU8 > 4) {
            return nullptr;
        }
        pt.nd = static_cast<int>(ndU8);
        size_t cnt = 1;
        for (int di = 0; di < pt.nd; ++di) {
            int32_t dimVal = 0;
            if (!r.readI32LE(dimVal) || dimVal <= 0) {
                return nullptr;
            }
            pt.dims[di] = dimVal;
            cnt *= static_cast<size_t>(dimVal);
        }
        pt.count = cnt;
        pt.dataOffset = r.pos;
        pt.slabOffset = totalSlabFloats;
        totalSlabFloats += round_up_8(cnt);

        if (pt.kind == 0) {
            if (!r.skip(cnt * 4)) return nullptr;
        } else if (pt.kind == 1) {
            if (!r.skip(4 + cnt)) return nullptr;
        } else {
            if (!r.skip(static_cast<size_t>(pt.dims[0]) * 4 + cnt)) return nullptr;
        }
        meta.emplace(std::move(name), pt);
    }

    // Allocate one 32-byte aligned slab for all dequantized float weights.
    float* slab = static_cast<float*>(aligned_alloc_32(totalSlabFloats * sizeof(float)));
    if (slab == nullptr) {
        return nullptr;
    }

    for (const auto& kv : meta) {
        const ParsedTensor& pt = kv.second;
        float* dst = slab + pt.slabOffset;
        ByteReader tr{bytes, byteLen, pt.dataOffset};
        if (pt.kind == 0) {
            std::memcpy(dst, tr.data + tr.pos, pt.count * sizeof(float));
        } else if (pt.kind == 1) {
            float scale = 0.0f;
            tr.readF32LE(scale);
            const int8_t* q = reinterpret_cast<const int8_t*>(tr.data + tr.pos);
            for (size_t i = 0; i < pt.count; ++i) {
                dst[i] = static_cast<float>(q[i]) * scale;
            }
        } else {
            const int rows = pt.dims[0];
            const size_t rowLen = pt.count / static_cast<size_t>(rows);
            const uint8_t* scaleBytes = tr.data + tr.pos;
            const int8_t* q = reinterpret_cast<const int8_t*>(tr.data + tr.pos + static_cast<size_t>(rows) * 4);
            for (int row = 0; row < rows; ++row) {
                float sc = 0.0f;
                std::memcpy(&sc, scaleBytes + static_cast<size_t>(row) * 4, 4);
                const size_t base = static_cast<size_t>(row) * rowLen;
                for (size_t j = 0; j < rowLen; ++j) {
                    dst[base + j] = static_cast<float>(q[base + j]) * sc;
                }
            }
        }
    }

    TlmEngine* eng = new (std::nothrow) TlmEngine();
    if (eng == nullptr) {
        std::free(slab);
        return nullptr;
    }

    eng->weightSlab_ = slab;
    eng->d_ = d;
    eng->heads_ = heads;
    eng->nEnc_ = nEnc;
    eng->nDec_ = nDec;
    eng->nTgt_ = nTgt;
    eng->sqrtD_ = std::sqrt(static_cast<float>(d));

    auto getTensor = [&](const std::string& name, const ParsedTensor** outPt) -> const float* {
        auto it = meta.find(name);
        if (it == meta.end()) return nullptr;
        if (outPt != nullptr) *outPt = &it->second;
        return slab + it->second.slabOffset;
    };

    auto getLin = [&](const std::string& prefix, LinWeights& out) -> bool {
        const ParsedTensor* wp = nullptr;
        const ParsedTensor* bp = nullptr;
        out.w = getTensor(prefix + ".weight", &wp);
        out.b = getTensor(prefix + ".bias", &bp);
        if (out.w == nullptr || out.b == nullptr || wp->nd < 2) return false;
        out.nOut = wp->dims[0];
        out.nIn = wp->dims[1];
        if (bp->count < static_cast<size_t>(out.nOut)) return false;
        return true;
    };

    auto getNorm = [&](const std::string& prefix, NormWeights& out) -> bool {
        const ParsedTensor* gp = nullptr;
        const ParsedTensor* bp = nullptr;
        out.g = getTensor(prefix + ".weight", &gp);
        out.b = getTensor(prefix + ".bias", &bp);
        if (out.g == nullptr || out.b == nullptr) return false;
        out.n = static_cast<int>(gp->count);
        if (bp->count < static_cast<size_t>(out.n)) return false;
        return true;
    };

    const ParsedTensor* sePt = nullptr;
    const ParsedTensor* spPt = nullptr;
    const ParsedTensor* tePt = nullptr;
    const ParsedTensor* tpPt = nullptr;
    eng->se_ = getTensor("se.weight", &sePt);
    eng->sp_ = getTensor("sp.weight", &spPt);
    eng->te_ = getTensor("te.weight", &tePt);
    eng->tp_ = getTensor("tp.weight", &tpPt);
    if (eng->se_ == nullptr || eng->sp_ == nullptr || eng->te_ == nullptr || eng->tp_ == nullptr) {
        delete eng;
        return nullptr;
    }

    eng->nSrc_ = static_cast<int>(sePt->count / static_cast<size_t>(d));
    eng->maxSrcPos_ = static_cast<int>(spPt->count / static_cast<size_t>(d));
    eng->maxPos_ = static_cast<int>(tpPt->count / static_cast<size_t>(d));
    if (eng->nSrc_ <= 0 || eng->maxSrcPos_ <= 0 || eng->maxPos_ <= 0 ||
        tePt->count < static_cast<size_t>(nTgt) * d) {
        delete eng;
        return nullptr;
    }

    if (!getNorm("ne", eng->ne_) || !getNorm("nd", eng->nd_) || !getLin("out", eng->outL_)) {
        delete eng;
        return nullptr;
    }
    if (eng->outL_.nOut != nTgt || eng->outL_.nIn != d) {
        delete eng;
        return nullptr;
    }

    eng->enc_.resize(static_cast<size_t>(nEnc));
    for (int l = 0; l < nEnc; ++l) {
        const std::string p = "enc." + std::to_string(l);
        EncLayer& el = eng->enc_[static_cast<size_t>(l)];
        if (!getNorm(p + ".n1", el.n1) ||
            !getLin(p + ".att.q", el.q) || !getLin(p + ".att.k", el.k) ||
            !getLin(p + ".att.v", el.v) || !getLin(p + ".att.o", el.o) ||
            !getNorm(p + ".n2", el.n2) ||
            !getLin(p + ".ff.a", el.fa) || !getLin(p + ".ff.b", el.fb)) {
            delete eng;
            return nullptr;
        }
    }

    eng->dec_.resize(static_cast<size_t>(nDec));
    for (int l = 0; l < nDec; ++l) {
        const std::string p = "dec." + std::to_string(l);
        DecLayer& dl = eng->dec_[static_cast<size_t>(l)];
        if (!getNorm(p + ".n1", dl.n1) ||
            !getLin(p + ".sa.q", dl.sq) || !getLin(p + ".sa.k", dl.sk) ||
            !getLin(p + ".sa.v", dl.sv) || !getLin(p + ".sa.o", dl.so) ||
            !getNorm(p + ".n2", dl.n2) ||
            !getLin(p + ".ca.q", dl.cq) || !getLin(p + ".ca.k", dl.ck) ||
            !getLin(p + ".ca.v", dl.cv) || !getLin(p + ".ca.o", dl.co) ||
            !getNorm(p + ".n3", dl.n3) ||
            !getLin(p + ".ff.a", dl.fa) || !getLin(p + ".ff.b", dl.fb)) {
            delete eng;
            return nullptr;
        }
    }

    eng->ffDim_ = eng->enc_[0].fa.nOut;
    const int scLen = std::max(64, std::max(eng->maxSrcPos_, eng->maxPos_));

    // Pre-allocate encoder scratch for up to maxSrcPos_ tokens.
    const size_t maxEncElems = static_cast<size_t>(eng->maxSrcPos_) * d;
    eng->encX_.assign(maxEncElems, 0.0f);
    eng->encY_.assign(maxEncElems, 0.0f);
    eng->encQ_.assign(maxEncElems, 0.0f);
    eng->encK_.assign(maxEncElems, 0.0f);
    eng->encV_.assign(maxEncElems, 0.0f);
    eng->encA_.assign(maxEncElems, 0.0f);
    eng->encMem_.assign(maxEncElems, 0.0f);
    eng->encTmp_.assign(static_cast<size_t>(d), 0.0f);
    eng->encFf_.assign(static_cast<size_t>(eng->ffDim_), 0.0f);
    eng->encSc_.assign(static_cast<size_t>(scLen), 0.0f);

    // Determine worker count matching TlmTuning.maxHelperThreads and available CPU cores.
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    if (cores < 1) cores = 1;
    int helpers = std::min(maxHelpers, static_cast<int>(cores) - 1);
    if (helpers < 0) helpers = 0;
    if (helpers > kMaxTotalThreads - 1) helpers = kMaxTotalThreads - 1;
    eng->helpers_ = helpers;

    eng->scrs_.resize(static_cast<size_t>(helpers + 1));
    for (int i = 0; i <= helpers; ++i) {
        eng->scrs_[static_cast<size_t>(i)].init(d, eng->ffDim_, nDec, eng->maxPos_, nTgt, scLen);
    }

    // Touch GELU table once during load so first inference has zero static-init overhead.
    (void)gelu_table();

    if (helpers > 0) {
        eng->startPool(helpers);
    }
    return eng;
}

TlmEngine::~TlmEngine() {
    stopPool();
    if (weightSlab_ != nullptr) {
        std::free(weightSlab_);
        weightSlab_ = nullptr;
    }
}

void TlmEngine::startPool(int numHelpers) {
    threads_.resize(static_cast<size_t>(numHelpers));
    workerArgs_.resize(static_cast<size_t>(numHelpers));
    poolShutdown_ = false;
    jobGen_ = 0;
    pendingWorkers_ = 0;

    int created = 0;
    for (int i = 0; i < numHelpers; ++i) {
        workerArgs_[static_cast<size_t>(i)] = WorkerArg{this, i + 1};
        if (pthread_create(&threads_[static_cast<size_t>(i)], nullptr, &TlmEngine::workerEntry,
                           &workerArgs_[static_cast<size_t>(i)]) == 0) {
            created++;
        } else {
            break;
        }
    }
    if (created < numHelpers) {
        threads_.resize(static_cast<size_t>(created));
        helpers_ = created;
    }
    poolStarted_ = created > 0;
}

void TlmEngine::stopPool() {
    if (!poolStarted_) return;
    pthread_mutex_lock(&poolMu_);
    poolShutdown_ = true;
    pthread_cond_broadcast(&poolWorkCv_);
    pthread_mutex_unlock(&poolMu_);

    for (pthread_t t : threads_) {
        pthread_join(t, nullptr);
    }
    threads_.clear();
    workerArgs_.clear();
    poolStarted_ = false;
}

void* TlmEngine::workerEntry(void* arg) {
    WorkerArg* wa = static_cast<WorkerArg*>(arg);
#if defined(__ANDROID__)
    // Match WorkerThreads.boost() (Process.THREAD_PRIORITY_URGENT_DISPLAY = -8).
    setpriority(PRIO_PROCESS, 0, -8);
#endif
#if defined(__ANDROID__) || defined(__linux__)
    pthread_setname_np(pthread_self(), "tlm-score");
#endif
    wa->engine->workerLoop(wa->index);
    return nullptr;
}

void TlmEngine::workerLoop(int workerIdx) {
    uint64_t seenGen = 0;
    while (true) {
        pthread_mutex_lock(&poolMu_);
        while (!poolShutdown_ && jobGen_ == seenGen) {
            pthread_cond_wait(&poolWorkCv_, &poolMu_);
        }
        if (poolShutdown_) {
            pthread_mutex_unlock(&poolMu_);
            return;
        }
        seenGen = jobGen_;
        const int chunks = activeJob_.chunks;
        pthread_mutex_unlock(&poolMu_);

        if (workerIdx < chunks) {
            const int from = activeJob_.bounds[workerIdx];
            const int to = activeJob_.bounds[workerIdx + 1];
            const int st = scoreChunk(
                activeJob_.enc, activeJob_.order, from, to,
                activeJob_.flatTokens, activeJob_.offsets,
                activeJob_.outScores, scrs_[static_cast<size_t>(workerIdx)],
                activeJob_.cancelFlag, activeJob_.expectedGen
            );
            if (st == kStatusCancelled) {
                activeJob_.cancelled.store(1, std::memory_order_relaxed);
            }

            pthread_mutex_lock(&poolMu_);
            pendingWorkers_--;
            if (pendingWorkers_ == 0) {
                pthread_cond_signal(&poolDoneCv_);
            }
            pthread_mutex_unlock(&poolMu_);
        }
    }
}

int TlmEngine::encode(
    const int* srcIds, int srcLen,
    const std::atomic<int64_t>* cancelFlag, int64_t expectedGen,
    TlmEnc** outEnc
) {
    if (outEnc == nullptr || srcIds == nullptr || srcLen <= 0 || srcLen > maxSrcPos_) {
        return kStatusError;
    }
    for (int i = 0; i < srcLen; ++i) {
        if (srcIds[i] < 0 || srcIds[i] >= nSrc_) {
            return kStatusError;
        }
    }

    const int d = d_;
    const int s = srcLen;
    float* x = encX_.data();
    float* y = encY_.data();
    float* q = encQ_.data();
    float* k = encK_.data();
    float* v = encV_.data();
    float* a = encA_.data();
    float* mem = encMem_.data();
    float* tmp = encTmp_.data();
    float* ff = encFf_.data();
    float* sc = encSc_.data();

    for (int i = 0; i < s; ++i) {
        const float* emb = se_ + static_cast<size_t>(srcIds[i]) * d;
        const float* pos = sp_ + static_cast<size_t>(i) * d;
        float* xi = x + static_cast<size_t>(i) * d;
        for (int j = 0; j < d; ++j) {
            xi[j] = emb[j] * sqrtD_ + pos[j];
        }
    }

    for (int li = 0; li < nEnc_; ++li) {
        if (isCancelled(cancelFlag, expectedGen)) {
            return kStatusCancelled;
        }
        const EncLayer& l = enc_[static_cast<size_t>(li)];
        for (int i = 0; i < s; ++i) {
            const size_t off = static_cast<size_t>(i) * d;
            lnorm_f32(l.n1.g, l.n1.b, x + off, y + off, d);
            matvec_f32(l.q.w, l.q.b, y + off, q + off, l.q.nOut, l.q.nIn);
            matvec_f32(l.k.w, l.k.b, y + off, k + off, l.k.nOut, l.k.nIn);
            matvec_f32(l.v.w, l.v.b, y + off, v + off, l.v.nOut, l.v.nIn);
        }
        for (int i = 0; i < s; ++i) {
            const size_t off = static_cast<size_t>(i) * d;
            attend_f32(q + off, k, v, s, a + off, heads_, d, sc, nullptr);
            matvec_f32(l.o.w, l.o.b, a + off, tmp, l.o.nOut, l.o.nIn);
            add_inplace_f32(x + off, tmp, d);
        }
        for (int i = 0; i < s; ++i) {
            const size_t off = static_cast<size_t>(i) * d;
            lnorm_f32(l.n2.g, l.n2.b, x + off, y + off, d);
            matvec_f32(l.fa.w, l.fa.b, y + off, ff, l.fa.nOut, l.fa.nIn);
            gelu_inplace_f32(ff, ffDim_);
            matvec_f32(l.fb.w, l.fb.b, ff, tmp, l.fb.nOut, l.fb.nIn);
            add_inplace_f32(x + off, tmp, d);
        }
    }

    if (isCancelled(cancelFlag, expectedGen)) {
        return kStatusCancelled;
    }

    for (int i = 0; i < s; ++i) {
        const size_t off = static_cast<size_t>(i) * d;
        lnorm_f32(ne_.g, ne_.b, x + off, mem + off, d);
    }

    TlmEnc* enc = new (std::nothrow) TlmEnc();
    if (enc == nullptr) return kStatusError;
    enc->srcLen = s;
    enc->nDec = nDec_;
    enc->d = d;
    const size_t kvBytes = static_cast<size_t>(nDec_) * s * d * sizeof(float);
    enc->crossK = static_cast<float*>(aligned_alloc_32(kvBytes));
    enc->crossV = static_cast<float*>(aligned_alloc_32(kvBytes));
    if (enc->crossK == nullptr || enc->crossV == nullptr) {
        delete enc;
        return kStatusError;
    }

    for (int li = 0; li < nDec_; ++li) {
        const DecLayer& dl = dec_[static_cast<size_t>(li)];
        float* ck = enc->layerK(li);
        float* cv = enc->layerV(li);
        for (int i = 0; i < s; ++i) {
            const size_t off = static_cast<size_t>(i) * d;
            matvec_f32(dl.ck.w, dl.ck.b, mem + off, ck + off, dl.ck.nOut, dl.ck.nIn);
            matvec_f32(dl.cv.w, dl.cv.b, mem + off, cv + off, dl.cv.nOut, dl.cv.nIn);
        }
    }

    *outEnc = enc;
    return kStatusOk;
}

void TlmEngine::step(const TlmEnc* enc, DecCache& st, int token, int pos, WorkerScr& r, float* outLogProbs) const {
    const int d = d_;
    const int s = enc->srcLen;
    float* x = r.x.data();
    float* y = r.y.data();
    float* q = r.q.data();
    float* a = r.a.data();
    float* tmp = r.tmp.data();
    float* ff = r.ff.data();
    float* sc = r.sc.data();

    const float* emb = te_ + static_cast<size_t>(token) * d;
    const float* tp = tp_ + static_cast<size_t>(pos) * d;
    for (int j = 0; j < d; ++j) {
        x[j] = emb[j] * sqrtD_ + tp[j];
    }

    for (int li = 0; li < nDec_; ++li) {
        const DecLayer& l = dec_[static_cast<size_t>(li)];
        float* stK = st.layerK(li);
        float* stV = st.layerV(li);
        lnorm_f32(l.n1.g, l.n1.b, x, y, d);
        matvec_f32(l.sq.w, l.sq.b, y, q, l.sq.nOut, l.sq.nIn);
        matvec_f32(l.sk.w, l.sk.b, y, stK + static_cast<size_t>(pos) * d, l.sk.nOut, l.sk.nIn);
        matvec_f32(l.sv.w, l.sv.b, y, stV + static_cast<size_t>(pos) * d, l.sv.nOut, l.sv.nIn);
        attend_f32(q, stK, stV, pos + 1, a, heads_, d, sc, nullptr);
        matvec_f32(l.so.w, l.so.b, a, tmp, l.so.nOut, l.so.nIn);
        add_inplace_f32(x, tmp, d);

        lnorm_f32(l.n2.g, l.n2.b, x, y, d);
        matvec_f32(l.cq.w, l.cq.b, y, q, l.cq.nOut, l.cq.nIn);
        attend_f32(q, enc->layerK(li), enc->layerV(li), s, a, heads_, d, sc, nullptr);
        matvec_f32(l.co.w, l.co.b, a, tmp, l.co.nOut, l.co.nIn);
        add_inplace_f32(x, tmp, d);

        lnorm_f32(l.n3.g, l.n3.b, x, y, d);
        matvec_f32(l.fa.w, l.fa.b, y, ff, l.fa.nOut, l.fa.nIn);
        gelu_inplace_f32(ff, ffDim_);
        matvec_f32(l.fb.w, l.fb.b, ff, tmp, l.fb.nOut, l.fb.nIn);
        add_inplace_f32(x, tmp, d);
    }

    lnorm_f32(nd_.g, nd_.b, x, y, d);
    matvec_f32(outL_.w, outL_.b, y, outLogProbs, outL_.nOut, outL_.nIn);

    float mx = outLogProbs[0];
    for (int i = 1; i < nTgt_; ++i) {
        if (outLogProbs[i] > mx) mx = outLogProbs[i];
    }
    float z = 0.0f;
    for (int i = 0; i < nTgt_; ++i) {
        z += std::exp(outLogProbs[i] - mx);
    }
    const float lz = mx + std::log(z);
    for (int i = 0; i < nTgt_; ++i) {
        outLogProbs[i] -= lz;
    }
}

int TlmEngine::scoreChunk(
    const TlmEnc* enc,
    const int* order, int from, int to,
    const int* flatTokens, const int* offsets,
    float* outScores, WorkerScr& r,
    const std::atomic<int64_t>* cancelFlag, int64_t expectedGen
) const {
    r.consumedLen = 0;
    for (int oi = from; oi < to; ++oi) {
        if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;
        const int ci = order[oi];
        const int start = offsets[ci];
        const int tLen = offsets[ci + 1] - start;
        const int* t = flatTokens + start;
        int common = 0;
        const int cl = r.consumedLen;
        while (common < cl && common < tLen - 1 && r.consumed[static_cast<size_t>(common)] == t[common]) {
            common++;
        }
        for (int j = common; j < tLen - 1; ++j) {
            if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;
            step(enc, r.dec, t[j], j, r, r.lp.data() + static_cast<size_t>(j) * nTgt_);
            r.consumed[static_cast<size_t>(j)] = t[j];
        }
        r.consumedLen = tLen - 1;
        float s = 0.0f;
        for (int j = 0; j < tLen - 1; ++j) {
            s += r.lp[static_cast<size_t>(j) * nTgt_ + t[j + 1]];
        }
        outScores[ci] = s;
    }
    return kStatusOk;
}

int TlmEngine::score(
    const TlmEnc* enc,
    const int* flatTokens, int flatLen,
    const int* offsets, int nCands,
    float* outScores,
    const std::atomic<int64_t>* cancelFlag, int64_t expectedGen
) {
    if (enc == nullptr || offsets == nullptr || outScores == nullptr || nCands < 0) {
        return kStatusError;
    }
    for (int ci = 0; ci < nCands; ++ci) {
        outScores[ci] = -1e9f;
    }
    if (nCands == 0) return kStatusOk;

    scoreOrder_.clear();
    scoreOrder_.reserve(static_cast<size_t>(nCands));
    for (int ci = 0; ci < nCands; ++ci) {
        const int start = offsets[ci];
        const int end = offsets[ci + 1];
        const int len = end - start;
        if (len < 2 || start < 0 || end > flatLen || (len - 1) > maxPos_) {
            continue;
        }
        bool valid = true;
        for (int j = start; j < end; ++j) {
            if (flatTokens[j] < 0 || flatTokens[j] >= nTgt_) {
                valid = false;
                break;
            }
        }
        if (valid) {
            scoreOrder_.push_back(ci);
        }
    }

    const int ok = static_cast<int>(scoreOrder_.size());
    if (ok == 0) return kStatusOk;

    // Sort lexicographically by token sequence so adjacent candidates share prefixes.
    std::stable_sort(scoreOrder_.begin(), scoreOrder_.end(), [&](int a, int b) {
        const int sa = offsets[a];
        const int la = offsets[a + 1] - sa;
        const int sb = offsets[b];
        const int lb = offsets[b + 1] - sb;
        int i = 0;
        while (i < la && i < lb && flatTokens[sa + i] == flatTokens[sb + i]) {
            i++;
        }
        if (i < la && i < lb) return flatTokens[sa + i] < flatTokens[sb + i];
        return la < lb;
    });

    int chunks = 1;
    if (poolStarted_ && ok >= kParallelMin) {
        chunks = std::min(helpers_ + 1, ok / kMinPerChunk);
        if (chunks < 1) chunks = 1;
    }

    if (chunks == 1) {
        return scoreChunk(enc, scoreOrder_.data(), 0, ok, flatTokens, offsets, outScores, scrs_[0], cancelFlag, expectedGen);
    }

    // Dispatch chunks 1..chunks-1 to worker threads; run chunk 0 on caller thread.
    pthread_mutex_lock(&poolMu_);
    activeJob_.enc = enc;
    activeJob_.order = scoreOrder_.data();
    activeJob_.flatTokens = flatTokens;
    activeJob_.offsets = offsets;
    activeJob_.outScores = outScores;
    activeJob_.cancelFlag = cancelFlag;
    activeJob_.expectedGen = expectedGen;
    activeJob_.chunks = chunks;
    activeJob_.cancelled.store(0, std::memory_order_relaxed);
    for (int c = 0; c <= chunks; ++c) {
        activeJob_.bounds[c] = (ok * c) / chunks;
    }
    pendingWorkers_ = chunks - 1;
    jobGen_++;
    pthread_cond_broadcast(&poolWorkCv_);
    pthread_mutex_unlock(&poolMu_);

    const int mainSt = scoreChunk(
        enc, scoreOrder_.data(), activeJob_.bounds[0], activeJob_.bounds[1],
        flatTokens, offsets, outScores, scrs_[0], cancelFlag, expectedGen
    );

    pthread_mutex_lock(&poolMu_);
    while (pendingWorkers_ > 0) {
        pthread_cond_wait(&poolDoneCv_, &poolMu_);
    }
    pthread_mutex_unlock(&poolMu_);

    if (mainSt == kStatusCancelled || activeJob_.cancelled.load(std::memory_order_relaxed) != 0) {
        return kStatusCancelled;
    }
    return kStatusOk;
}

int TlmEngine::beam(
    const TlmEnc* enc, int k,
    int* outTokens, float* outScores,
    const std::atomic<int64_t>* cancelFlag, int64_t expectedGen
) {
    if (enc == nullptr || k <= 0 || outTokens == nullptr || outScores == nullptr) {
        return kStatusError;
    }

    const int V = nTgt_;
    const int capacity = k * V;
    if (beamK_ != k) {
        beamK_ = k;
        beamStatesA_.resize(static_cast<size_t>(k));
        beamStatesB_.resize(static_cast<size_t>(k));
        for (int i = 0; i < k; ++i) {
            beamStatesA_[static_cast<size_t>(i)].init(nDec_, maxPos_, d_);
            beamStatesB_[static_cast<size_t>(i)].init(nDec_, maxPos_, d_);
        }
        beamYs_.resize(static_cast<size_t>(k) * kBeamMaxLen);
        beamYsNext_.resize(static_cast<size_t>(k) * kBeamMaxLen);
        beamSc_.resize(static_cast<size_t>(k));
        beamNewSc_.resize(static_cast<size_t>(k));
        beamFin_.resize(static_cast<size_t>(k));
        beamNewFin_.resize(static_cast<size_t>(k));
        beamCScore_.resize(static_cast<size_t>(capacity));
        beamCB_.resize(static_cast<size_t>(capacity));
        beamCV_.resize(static_cast<size_t>(capacity));
        beamPicked_.resize(static_cast<size_t>(capacity));
        beamLp_.resize(static_cast<size_t>(V));
        beamTopB_.resize(static_cast<size_t>(k));
        beamTopV_.resize(static_cast<size_t>(k));
        beamTopS_.resize(static_cast<size_t>(k));
    }

    WorkerScr& r = scrs_[0];
    std::vector<DecCache>* states = &beamStatesA_;
    std::vector<DecCache>* next = &beamStatesB_;
    int* ys = beamYs_.data();
    int* ysNext = beamYsNext_.data();
    float* sc = beamSc_.data();
    float* newSc = beamNewSc_.data();
    uint8_t* fin = beamFin_.data();
    uint8_t* newFin = beamNewFin_.data();
    float* cScore = beamCScore_.data();
    int* cB = beamCB_.data();
    int* cV = beamCV_.data();
    uint8_t* picked = beamPicked_.data();
    float* lp = beamLp_.data();
    int* topB = beamTopB_.data();
    int* topV = beamTopV_.data();
    float* topS = beamTopS_.data();

    std::memset(ys, 0, static_cast<size_t>(k) * kBeamMaxLen * sizeof(int));
    for (int b = 0; b < k; ++b) {
        ys[b * kBeamMaxLen] = 1;  // BOS
        sc[b] = (b == 0) ? 0.0f : -1e9f;
        fin[b] = 0;
    }

    const int maxSteps = std::min(kBeamMaxSteps, maxPos_);
    int len = 1;
    for (int st = 0; st < maxSteps; ++st) {
        if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;
        const int l = len;
        int m = 0;
        for (int b = 0; b < k; ++b) {
            if (fin[b]) {
                cScore[m] = sc[b];
                cB[m] = b;
                cV[m] = 0;
                m++;
                continue;
            }
            if (sc[b] < -5e8f) continue;
            if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;
            step(enc, (*states)[static_cast<size_t>(b)], ys[b * kBeamMaxLen + (l - 1)], l - 1, r, lp);
            const float base = sc[b];
            for (int v = 2; v < V; ++v) {
                cScore[m] = base + lp[v];
                cB[m] = b;
                cV[m] = v;
                m++;
            }
        }
        if (m == 0) break;

        std::memset(picked, 0, static_cast<size_t>(m));
        const int n = std::min(k, m);
        for (int t = 0; t < n; ++t) {
            int best = -1;
            for (int i = 0; i < m; ++i) {
                if (picked[i]) continue;
                if (best < 0 || cScore[i] > cScore[best] ||
                    (cScore[i] == cScore[best] && cB[i] * V + cV[i] < cB[best] * V + cV[best])) {
                    best = i;
                }
            }
            picked[best] = 1;
            topB[t] = cB[best];
            topV[t] = cV[best];
            topS[t] = cScore[best];
        }

        for (int i = 0; i < k; ++i) {
            if (i < n) {
                const int srcB = topB[i];
                (*next)[static_cast<size_t>(i)].copyFrom((*states)[static_cast<size_t>(srcB)], l);
                std::memcpy(ysNext + i * kBeamMaxLen, ys + srcB * kBeamMaxLen, static_cast<size_t>(l) * sizeof(int));
                ysNext[i * kBeamMaxLen + l] = topV[i];
                newFin[i] = (fin[srcB] || topV[i] == 2) ? 1 : 0;
                newSc[i] = topS[i];
            } else {
                std::memcpy(ysNext + i * kBeamMaxLen, ys, static_cast<size_t>(l) * sizeof(int));
                ysNext[i * kBeamMaxLen + l] = 0;
                newFin[i] = 1;
                newSc[i] = -1e9f;
            }
        }

        std::swap(states, next);
        std::swap(ys, ysNext);
        std::swap(fin, newFin);
        std::swap(sc, newSc);
        len = l + 1;

        bool all = true;
        for (int i = 0; i < k; ++i) {
            if (!fin[i]) {
                all = false;
                break;
            }
        }
        if (all) break;
    }

    std::memcpy(outTokens, ys, static_cast<size_t>(k) * kBeamMaxLen * sizeof(int));
    std::memcpy(outScores, sc, static_cast<size_t>(k) * sizeof(float));
    return len;
}

// ---- Stage-2 bidirectional context reranker (TlmCtx) ----

TlmCtx* TlmCtx::create(const uint8_t* bytes, size_t byteLen, int heads) {
    if (bytes == nullptr || byteLen < 8 || heads <= 0) {
        return nullptr;
    }

    ByteReader r{bytes, byteLen, 0};
    if (bytes[0] != 'T' || bytes[1] != 'L' || bytes[2] != 'W' || bytes[3] != '1') {
        return nullptr;
    }
    r.pos = 4;

    int32_t nTensors = 0;
    if (!r.readI32LE(nTensors) || nTensors <= 0) {
        return nullptr;
    }

    std::unordered_map<std::string, ParsedTensor> meta;
    meta.reserve(static_cast<size_t>(nTensors));
    size_t totalSlabFloats = 0;

    for (int32_t ti = 0; ti < nTensors; ++ti) {
        uint16_t nameLen = 0;
        if (!r.readU16LE(nameLen) || !r.has(nameLen)) {
            return nullptr;
        }
        std::string name(reinterpret_cast<const char*>(r.data + r.pos), nameLen);
        r.pos += nameLen;

        ParsedTensor pt;
        uint8_t ndU8 = 0;
        if (!r.readU8(pt.kind) || !r.readU8(ndU8) || ndU8 == 0 || ndU8 > 4) {
            return nullptr;
        }
        pt.nd = static_cast<int>(ndU8);
        size_t cnt = 1;
        for (int di = 0; di < pt.nd; ++di) {
            int32_t dimVal = 0;
            if (!r.readI32LE(dimVal) || dimVal <= 0) {
                return nullptr;
            }
            pt.dims[di] = dimVal;
            cnt *= static_cast<size_t>(dimVal);
        }
        pt.count = cnt;
        pt.dataOffset = r.pos;

        // Keep row-quantized "emb" (kind == 2) out of the float slab to save ~9.4 MB RAM.
        const bool keepRowQuantized = (name == "emb" && pt.kind == 2);
        if (!keepRowQuantized) {
            pt.slabOffset = totalSlabFloats;
            totalSlabFloats += round_up_8(cnt);
        } else {
            pt.slabOffset = 0;
        }

        if (pt.kind == 0) {
            if (!r.skip(cnt * 4)) return nullptr;
        } else if (pt.kind == 1) {
            if (!r.skip(4 + cnt)) return nullptr;
        } else {
            if (!r.skip(static_cast<size_t>(pt.dims[0]) * 4 + cnt)) return nullptr;
        }
        meta.emplace(std::move(name), pt);
    }

    auto embIt = meta.find("emb");
    if (embIt == meta.end() || embIt->second.nd < 2) {
        return nullptr;
    }
    const ParsedTensor& embPt = embIt->second;
    const int vocabSize = embPt.dims[0];
    const int d = embPt.dims[1];
    if (vocabSize <= 0 || d <= 0 || (d % heads) != 0) {
        return nullptr;
    }

    float* slab = static_cast<float*>(aligned_alloc_32(totalSlabFloats * sizeof(float)));
    if (slab == nullptr) {
        return nullptr;
    }

    for (const auto& kv : meta) {
        const ParsedTensor& pt = kv.second;
        if (kv.first == "emb" && pt.kind == 2) {
            continue;
        }
        float* dst = slab + pt.slabOffset;
        ByteReader tr{bytes, byteLen, pt.dataOffset};
        if (pt.kind == 0) {
            std::memcpy(dst, tr.data + tr.pos, pt.count * sizeof(float));
        } else if (pt.kind == 1) {
            float scale = 0.0f;
            tr.readF32LE(scale);
            const int8_t* q = reinterpret_cast<const int8_t*>(tr.data + tr.pos);
            for (size_t i = 0; i < pt.count; ++i) {
                dst[i] = static_cast<float>(q[i]) * scale;
            }
        } else {
            const int rows = pt.dims[0];
            const size_t rowLen = pt.count / static_cast<size_t>(rows);
            const uint8_t* scaleBytes = tr.data + tr.pos;
            const int8_t* q = reinterpret_cast<const int8_t*>(tr.data + tr.pos + static_cast<size_t>(rows) * 4);
            for (int row = 0; row < rows; ++row) {
                float sc = 0.0f;
                std::memcpy(&sc, scaleBytes + static_cast<size_t>(row) * 4, 4);
                const size_t base = static_cast<size_t>(row) * rowLen;
                for (size_t j = 0; j < rowLen; ++j) {
                    dst[base + j] = static_cast<float>(q[base + j]) * sc;
                }
            }
        }
    }

    TlmCtx* ctx = new (std::nothrow) TlmCtx();
    if (ctx == nullptr) {
        std::free(slab);
        return nullptr;
    }

    ctx->weightSlab_ = slab;
    ctx->vocabSize_ = vocabSize;
    ctx->d_ = d;
    ctx->heads_ = heads;

    if (embPt.kind == 2) {
        const size_t scaleBytesLen = static_cast<size_t>(vocabSize) * sizeof(float);
        ctx->embRowScale_.resize(static_cast<size_t>(vocabSize));
        std::memcpy(ctx->embRowScale_.data(), bytes + embPt.dataOffset, scaleBytesLen);
        ctx->embQ_.resize(embPt.count);
        std::memcpy(ctx->embQ_.data(), bytes + embPt.dataOffset + scaleBytesLen, embPt.count);
    } else {
        ctx->embF_ = slab + embPt.slabOffset;
    }

    auto getTensor = [&](const std::string& name, const ParsedTensor** outPt) -> const float* {
        auto it = meta.find(name);
        if (it == meta.end()) return nullptr;
        if (outPt != nullptr) *outPt = &it->second;
        return slab + it->second.slabOffset;
    };

    auto getLin = [&](const std::string& prefix, LinWeights& out) -> bool {
        const ParsedTensor* wp = nullptr;
        const ParsedTensor* bp = nullptr;
        out.w = getTensor(prefix + ".weight", &wp);
        out.b = getTensor(prefix + ".bias", &bp);
        if (out.w == nullptr || out.b == nullptr || wp->nd < 2) return false;
        out.nOut = wp->dims[0];
        out.nIn = wp->dims[1];
        if (bp->count < static_cast<size_t>(out.nOut)) return false;
        return true;
    };

    auto getNorm = [&](const std::string& prefix, NormWeights& out) -> bool {
        const ParsedTensor* gp = nullptr;
        const ParsedTensor* bp = nullptr;
        out.g = getTensor(prefix + ".weight", &gp);
        out.b = getTensor(prefix + ".bias", &bp);
        if (out.g == nullptr || out.b == nullptr) return false;
        out.n = static_cast<int>(gp->count);
        if (bp->count < static_cast<size_t>(out.n)) return false;
        return true;
    };

    const ParsedTensor* posPt = nullptr;
    const ParsedTensor* cbiasPt = nullptr;
    ctx->pos_ = getTensor("pos", &posPt);
    ctx->cbias_ = getTensor("cbias", &cbiasPt);
    if (ctx->pos_ == nullptr || ctx->cbias_ == nullptr) {
        delete ctx;
        return nullptr;
    }
    if (posPt->count == 0 || (posPt->count % static_cast<size_t>(d)) != 0 ||
        cbiasPt->count < static_cast<size_t>(vocabSize)) {
        delete ctx;
        return nullptr;
    }
    ctx->W_ = static_cast<int>(posPt->count / static_cast<size_t>(d));
    ctx->centre_ = ctx->W_ / 2;

    int nL = 0;
    while (nL < 16 && meta.find("blocks." + std::to_string(nL) + ".qkv.weight") != meta.end()) {
        nL++;
    }
    if (nL <= 0) {
        delete ctx;
        return nullptr;
    }
    ctx->nL_ = nL;
    ctx->blocks_.resize(static_cast<size_t>(nL));
    int maxFf = 0;
    for (int l = 0; l < nL; ++l) {
        const std::string p = "blocks." + std::to_string(l);
        CtxBlock& blk = ctx->blocks_[static_cast<size_t>(l)];
        if (!getNorm(p + ".ln1", blk.ln1) ||
            !getLin(p + ".qkv", blk.qkv) ||
            !getLin(p + ".o", blk.o) ||
            !getNorm(p + ".ln2", blk.ln2) ||
            !getLin(p + ".f1", blk.f1) ||
            !getLin(p + ".f2", blk.f2)) {
            delete ctx;
            return nullptr;
        }
        if (blk.ln1.n != d || blk.ln2.n != d ||
            blk.qkv.nOut != 3 * d || blk.qkv.nIn != d ||
            blk.o.nOut != d || blk.o.nIn != d ||
            blk.f1.nIn != d || blk.f1.nOut <= 0 ||
            blk.f2.nOut != d || blk.f2.nIn != blk.f1.nOut) {
            delete ctx;
            return nullptr;
        }
        if (blk.f1.nOut > maxFf) maxFf = blk.f1.nOut;
    }
    ctx->ffDim_ = maxFf;

    if (!getNorm("ln", ctx->lnF_) || !getLin("proj", ctx->proj_)) {
        delete ctx;
        return nullptr;
    }
    if (ctx->lnF_.n != d || ctx->proj_.nOut != d || ctx->proj_.nIn != d) {
        delete ctx;
        return nullptr;
    }

    const size_t wd = static_cast<size_t>(ctx->W_) * static_cast<size_t>(d);
    ctx->x_.assign(wd, 0.0f);
    ctx->y_.assign(wd, 0.0f);
    ctx->qkv_.assign(wd * 3, 0.0f);
    ctx->k_.assign(wd, 0.0f);
    ctx->v_.assign(wd, 0.0f);
    ctx->a_.assign(static_cast<size_t>(d), 0.0f);
    ctx->tmp_.assign(static_cast<size_t>(d), 0.0f);
    ctx->sc_.assign(static_cast<size_t>(ctx->W_ + 1), 0.0f);
    ctx->ff_.assign(static_cast<size_t>(ctx->ffDim_), 0.0f);
    ctx->hn_.assign(static_cast<size_t>(d), 0.0f);
    ctx->h_.assign(static_cast<size_t>(d), 0.0f);
    ctx->e_.assign(static_cast<size_t>(d), 0.0f);
    ctx->skip_.assign(static_cast<size_t>(ctx->W_), 0);

    ctx->cacheKeys_.assign(static_cast<size_t>(kCacheCap) * static_cast<size_t>(ctx->W_), 0);
    ctx->cacheVals_.assign(static_cast<size_t>(kCacheCap) * static_cast<size_t>(d), 0.0f);

    (void)gelu_table();
    return ctx;
}

TlmCtx::~TlmCtx() {
    if (weightSlab_ != nullptr) {
        std::free(weightSlab_);
        weightSlab_ = nullptr;
    }
}

void TlmCtx::dequantRow(int id, float* out) const {
    const size_t base = static_cast<size_t>(id) * static_cast<size_t>(d_);
    if (embF_ != nullptr) {
        std::memcpy(out, embF_ + base, static_cast<size_t>(d_) * sizeof(float));
        return;
    }
    const float s = embRowScale_[static_cast<size_t>(id)];
    const int8_t* q = embQ_.data() + base;
    for (int j = 0; j < d_; ++j) {
        out[j] = static_cast<float>(q[j]) * s;
    }
}

uint64_t TlmCtx::hashWin(const int* win, int len) {
    uint64_t h = 14695981039346656037ULL;
    for (int i = 0; i < len; ++i) {
        h ^= static_cast<uint64_t>(static_cast<uint32_t>(win[i]));
        h *= 1099511628211ULL;
    }
    return h;
}

void TlmCtx::cacheMoveToFront(int slot) {
    if (slot == cacheHead_) return;
    CacheSlot& cs = cacheSlots_[slot];
    if (cs.prev >= 0) cacheSlots_[cs.prev].next = cs.next;
    if (cs.next >= 0) cacheSlots_[cs.next].prev = cs.prev;
    if (slot == cacheTail_) cacheTail_ = cs.prev;

    cs.prev = -1;
    cs.next = cacheHead_;
    if (cacheHead_ >= 0) cacheSlots_[cacheHead_].prev = slot;
    cacheHead_ = slot;
    if (cacheTail_ < 0) cacheTail_ = slot;
}

const float* TlmCtx::cacheLookup(const int* win) {
    if (cacheSize_ == 0) return nullptr;
    const uint64_t h = hashWin(win, W_);
    const size_t keyBytes = static_cast<size_t>(W_) * sizeof(int);
    for (int slot = cacheHead_; slot >= 0; slot = cacheSlots_[slot].next) {
        if (cacheSlots_[slot].hash == h) {
            const int* kptr = cacheKeys_.data() + static_cast<size_t>(slot) * static_cast<size_t>(W_);
            if (std::memcmp(kptr, win, keyBytes) == 0) {
                cacheMoveToFront(slot);
                return cacheVals_.data() + static_cast<size_t>(slot) * static_cast<size_t>(d_);
            }
        }
    }
    return nullptr;
}

const float* TlmCtx::cacheInsert(const int* win, const float* hVec) {
    int slot = -1;
    if (cacheSize_ < kCacheCap) {
        slot = cacheSize_++;
        CacheSlot& cs = cacheSlots_[slot];
        cs.used = true;
        cs.prev = -1;
        cs.next = cacheHead_;
        if (cacheHead_ >= 0) cacheSlots_[cacheHead_].prev = slot;
        cacheHead_ = slot;
        if (cacheTail_ < 0) cacheTail_ = slot;
    } else {
        slot = cacheTail_;
        cacheMoveToFront(slot);
    }
    cacheSlots_[slot].hash = hashWin(win, W_);
    std::memcpy(
        cacheKeys_.data() + static_cast<size_t>(slot) * static_cast<size_t>(W_),
        win,
        static_cast<size_t>(W_) * sizeof(int)
    );
    float* dst = cacheVals_.data() + static_cast<size_t>(slot) * static_cast<size_t>(d_);
    std::memcpy(dst, hVec, static_cast<size_t>(d_) * sizeof(float));
    return dst;
}

int TlmCtx::encodeWindow(const int* win, const std::atomic<int64_t>* cancelFlag, int64_t expectedGen) {
    if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;

    const int n = W_;
    const int d = d_;
    const size_t dBytes = static_cast<size_t>(d) * sizeof(float);

    for (int i = 0; i < n; ++i) {
        skip_[static_cast<size_t>(i)] = (win[i] == 0) ? 1 : 0;
    }
    for (int i = 0; i < n; ++i) {
        if (skip_[static_cast<size_t>(i)]) continue;
        float* xi = x_.data() + static_cast<size_t>(i) * d;
        dequantRow(win[i], xi);
        add_inplace_f32(xi, pos_ + static_cast<size_t>(i) * d, d);
    }

    for (int bi = 0; bi < nL_; ++bi) {
        if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;
        const CtxBlock& b = blocks_[static_cast<size_t>(bi)];
        const bool last = (bi == nL_ - 1);

        for (int i = 0; i < n; ++i) {
            if (skip_[static_cast<size_t>(i)]) continue;
            if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;
            const float* xi = x_.data() + static_cast<size_t>(i) * d;
            float* yi = y_.data() + static_cast<size_t>(i) * d;
            float* qkvi = qkv_.data() + static_cast<size_t>(i) * 3 * d;
            lnorm_f32(b.ln1.g, b.ln1.b, xi, yi, d);
            matvec_f32(b.qkv.w, b.qkv.b, yi, qkvi, 3 * d, d);
            std::memcpy(k_.data() + static_cast<size_t>(i) * d, qkvi + d, dBytes);
            std::memcpy(v_.data() + static_cast<size_t>(i) * d, qkvi + 2 * d, dBytes);
        }

        for (int i = 0; i < n; ++i) {
            if (last && i != centre_) continue;
            if (skip_[static_cast<size_t>(i)]) continue;
            if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;
            float* xi = x_.data() + static_cast<size_t>(i) * d;
            float* yi = y_.data() + static_cast<size_t>(i) * d;
            const float* qi = qkv_.data() + static_cast<size_t>(i) * 3 * d;
            attend_f32(qi, k_.data(), v_.data(), n, a_.data(), heads_, d, sc_.data(), skip_.data());
            matvec_f32(b.o.w, b.o.b, a_.data(), tmp_.data(), d, d);
            add_inplace_f32(xi, tmp_.data(), d);
            lnorm_f32(b.ln2.g, b.ln2.b, xi, yi, d);
            matvec_f32(b.f1.w, b.f1.b, yi, ff_.data(), b.f1.nOut, d);
            gelu_inplace_f32(ff_.data(), b.f1.nOut);
            matvec_f32(b.f2.w, b.f2.b, ff_.data(), tmp_.data(), d, b.f1.nOut);
            add_inplace_f32(xi, tmp_.data(), d);
        }
    }

    if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;
    lnorm_f32(lnF_.g, lnF_.b, x_.data() + static_cast<size_t>(centre_) * d, hn_.data(), d);
    matvec_f32(proj_.w, proj_.b, hn_.data(), h_.data(), d, d);
    return kStatusOk;
}

int TlmCtx::score(
    const int* win, int winLen,
    const int* cand, int nCand,
    float* outLogits,
    const std::atomic<int64_t>* cancelFlag, int64_t expectedGen
) {
    if (win == nullptr || winLen != W_ || nCand < 0) {
        return kStatusError;
    }
    if (nCand > 0 && (cand == nullptr || outLogits == nullptr)) {
        return kStatusError;
    }
    for (int i = 0; i < W_; ++i) {
        if (win[i] < 0 || win[i] >= vocabSize_) {
            return kStatusError;
        }
    }
    for (int i = 0; i < nCand; ++i) {
        if (cand[i] < 0 || cand[i] >= vocabSize_) {
            return kStatusError;
        }
    }

    if (isCancelled(cancelFlag, expectedGen)) return kStatusCancelled;

    const float* hv = cacheLookup(win);
    if (hv == nullptr) {
        const int st = encodeWindow(win, cancelFlag, expectedGen);
        if (st != kStatusOk) return st;
        hv = cacheInsert(win, h_.data());
    }

    for (int ci = 0; ci < nCand; ++ci) {
        const int cid = cand[ci];
        dequantRow(cid, e_.data());
        outLogits[ci] = cbias_[cid] + dot_f32(hv, e_.data(), d_);
    }
    return kStatusOk;
}

}  // namespace tlm

namespace {

inline jlong ptrToJlong(void* p) {
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(p));
}

template <typename T>
inline T* jlongToPtr(jlong v) {
    if (v == 0 || v == -1) return nullptr;
    return reinterpret_cast<T*>(static_cast<uintptr_t>(v));
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_loadModel(
    JNIEnv* env, jclass,
    jbyteArray bytesArr, jint d, jint heads, jint nEnc, jint nDec, jint nTgt, jint maxHelpers
) {
    if (bytesArr == nullptr) return 0;
    const jsize len = env->GetArrayLength(bytesArr);
    if (len <= 0) return 0;
    jbyte* raw = env->GetByteArrayElements(bytesArr, nullptr);
    if (raw == nullptr) return 0;
    tlm::TlmEngine* eng = tlm::TlmEngine::create(
        reinterpret_cast<const uint8_t*>(raw), static_cast<size_t>(len),
        d, heads, nEnc, nDec, nTgt, maxHelpers
    );
    env->ReleaseByteArrayElements(bytesArr, raw, JNI_ABORT);
    return ptrToJlong(eng);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_freeModel(JNIEnv*, jclass, jlong modelPtr) {
    tlm::TlmEngine* eng = jlongToPtr<tlm::TlmEngine>(modelPtr);
    delete eng;
}

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_nativeEncode(
    JNIEnv* env, jclass,
    jlong modelPtr, jintArray srcIdsArr, jlong cancelFlagPtr, jlong expectedGen
) {
    tlm::TlmEngine* eng = jlongToPtr<tlm::TlmEngine>(modelPtr);
    if (eng == nullptr || srcIdsArr == nullptr) return 0;
    const jsize s = env->GetArrayLength(srcIdsArr);
    if (s <= 0) return 0;

    int srcStack[64];
    std::vector<int> srcHeap;
    int* src = srcStack;
    if (s > 64) {
        srcHeap.resize(static_cast<size_t>(s));
        src = srcHeap.data();
    }
    static_assert(sizeof(jint) == sizeof(int), "jint must be 32-bit int");
    env->GetIntArrayRegion(srcIdsArr, 0, s, reinterpret_cast<jint*>(src));

    const auto* cancelFlag = jlongToPtr<std::atomic<int64_t>>(cancelFlagPtr);
    tlm::TlmEnc* enc = nullptr;
    const int st = eng->encode(src, static_cast<int>(s), cancelFlag, static_cast<int64_t>(expectedGen), &enc);
    if (st == tlm::kStatusCancelled) return static_cast<jlong>(-1);
    if (st != tlm::kStatusOk || enc == nullptr) return 0;
    return ptrToJlong(enc);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_freeEnc(JNIEnv*, jclass, jlong encPtr) {
    tlm::TlmEnc* enc = jlongToPtr<tlm::TlmEnc>(encPtr);
    delete enc;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_nativeScore(
    JNIEnv* env, jclass,
    jlong modelPtr, jlong encPtr,
    jintArray flatTokensArr, jintArray offsetsArr, jfloatArray outScoresArr,
    jlong cancelFlagPtr, jlong expectedGen
) {
    tlm::TlmEngine* eng = jlongToPtr<tlm::TlmEngine>(modelPtr);
    const tlm::TlmEnc* enc = jlongToPtr<tlm::TlmEnc>(encPtr);
    if (eng == nullptr || enc == nullptr || flatTokensArr == nullptr ||
        offsetsArr == nullptr || outScoresArr == nullptr) {
        return tlm::kStatusError;
    }

    const jsize flatLen = env->GetArrayLength(flatTokensArr);
    const jsize offsetsLen = env->GetArrayLength(offsetsArr);
    const jsize nCands = env->GetArrayLength(outScoresArr);
    if (offsetsLen < nCands + 1) return tlm::kStatusError;

    int flatStack[2048];
    int offStack[256];
    float outStack[256];
    std::vector<int> flatHeap, offHeap;
    std::vector<float> outHeap;

    int* flat = (flatLen <= 2048) ? flatStack : (flatHeap.resize(static_cast<size_t>(flatLen)), flatHeap.data());
    int* off = (offsetsLen <= 256) ? offStack : (offHeap.resize(static_cast<size_t>(offsetsLen)), offHeap.data());
    float* out = (nCands <= 256) ? outStack : (outHeap.resize(static_cast<size_t>(nCands)), outHeap.data());

    if (flatLen > 0) env->GetIntArrayRegion(flatTokensArr, 0, flatLen, reinterpret_cast<jint*>(flat));
    env->GetIntArrayRegion(offsetsArr, 0, nCands + 1, reinterpret_cast<jint*>(off));

    const auto* cancelFlag = jlongToPtr<std::atomic<int64_t>>(cancelFlagPtr);
    const int st = eng->score(
        enc, flat, static_cast<int>(flatLen), off, static_cast<int>(nCands), out,
        cancelFlag, static_cast<int64_t>(expectedGen)
    );
    if (st == tlm::kStatusOk && nCands > 0) {
        env->SetFloatArrayRegion(outScoresArr, 0, nCands, out);
    }
    return st;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_nativeBeam(
    JNIEnv* env, jclass,
    jlong modelPtr, jlong encPtr, jint k,
    jintArray outTokensArr, jfloatArray outScoresArr,
    jlong cancelFlagPtr, jlong expectedGen
) {
    tlm::TlmEngine* eng = jlongToPtr<tlm::TlmEngine>(modelPtr);
    const tlm::TlmEnc* enc = jlongToPtr<tlm::TlmEnc>(encPtr);
    if (eng == nullptr || enc == nullptr || k <= 0 || outTokensArr == nullptr || outScoresArr == nullptr) {
        return tlm::kStatusError;
    }

    const jsize tokLen = env->GetArrayLength(outTokensArr);
    const jsize scLen = env->GetArrayLength(outScoresArr);
    if (tokLen < k * tlm::kBeamMaxLen || scLen < k) {
        return tlm::kStatusError;
    }

    int tokStack[16 * tlm::kBeamMaxLen];
    float scStack[16];
    std::vector<int> tokHeap;
    std::vector<float> scHeap;

    int* tok = (k <= 16) ? tokStack : (tokHeap.resize(static_cast<size_t>(k) * tlm::kBeamMaxLen), tokHeap.data());
    float* sc = (k <= 16) ? scStack : (scHeap.resize(static_cast<size_t>(k)), scHeap.data());

    const auto* cancelFlag = jlongToPtr<std::atomic<int64_t>>(cancelFlagPtr);
    const int len = eng->beam(enc, k, tok, sc, cancelFlag, static_cast<int64_t>(expectedGen));
    if (len > 0) {
        env->SetIntArrayRegion(outTokensArr, 0, k * tlm::kBeamMaxLen, reinterpret_cast<jint*>(tok));
        env->SetFloatArrayRegion(outScoresArr, 0, k, sc);
    }
    return len;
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

JNIEXPORT jlong JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_loadCtx(
    JNIEnv* env, jclass,
    jbyteArray bytesArr, jint heads
) {
    if (bytesArr == nullptr) return 0;
    const jsize len = env->GetArrayLength(bytesArr);
    if (len <= 0) return 0;
    jbyte* raw = env->GetByteArrayElements(bytesArr, nullptr);
    if (raw == nullptr) return 0;
    tlm::TlmCtx* ctx = tlm::TlmCtx::create(
        reinterpret_cast<const uint8_t*>(raw), static_cast<size_t>(len), heads
    );
    env->ReleaseByteArrayElements(bytesArr, raw, JNI_ABORT);
    return ptrToJlong(ctx);
}

JNIEXPORT void JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_freeCtx(JNIEnv*, jclass, jlong ctxPtr) {
    tlm::TlmCtx* ctx = jlongToPtr<tlm::TlmCtx>(ctxPtr);
    delete ctx;
}

JNIEXPORT jint JNICALL
Java_np_com_nepalikeyboard_tlm_TlmNative_nativeCtxScore(
    JNIEnv* env, jclass,
    jlong ctxPtr, jintArray winArr, jintArray candArr, jfloatArray outLogitsArr,
    jlong cancelFlagPtr, jlong expectedGen
) {
    tlm::TlmCtx* ctx = jlongToPtr<tlm::TlmCtx>(ctxPtr);
    if (ctx == nullptr || winArr == nullptr || candArr == nullptr || outLogitsArr == nullptr) {
        return tlm::kStatusError;
    }

    const jsize winLen = env->GetArrayLength(winArr);
    const jsize nCand = env->GetArrayLength(candArr);
    const jsize outLen = env->GetArrayLength(outLogitsArr);
    if (winLen <= 0 || nCand < 0 || outLen < nCand) {
        return tlm::kStatusError;
    }

    int winStack[32];
    int candStack[64];
    float outStack[64];
    std::vector<int> winHeap, candHeap;
    std::vector<float> outHeap;

    int* win = (winLen <= 32) ? winStack : (winHeap.resize(static_cast<size_t>(winLen)), winHeap.data());
    int* cand = (nCand <= 64) ? candStack : (candHeap.resize(static_cast<size_t>(nCand)), candHeap.data());
    float* out = (nCand <= 64) ? outStack : (outHeap.resize(static_cast<size_t>(nCand)), outHeap.data());

    static_assert(sizeof(jint) == sizeof(int), "jint must be 32-bit int");
    env->GetIntArrayRegion(winArr, 0, winLen, reinterpret_cast<jint*>(win));
    if (nCand > 0) {
        env->GetIntArrayRegion(candArr, 0, nCand, reinterpret_cast<jint*>(cand));
    }

    const auto* cancelFlag = jlongToPtr<std::atomic<int64_t>>(cancelFlagPtr);
    const int st = ctx->score(
        win, static_cast<int>(winLen),
        cand, static_cast<int>(nCand),
        out,
        cancelFlag, static_cast<int64_t>(expectedGen)
    );
    if (st == tlm::kStatusOk && nCand > 0) {
        env->SetFloatArrayRegion(outLogitsArr, 0, nCand, out);
    }
    return st;
}

}  // extern "C"
