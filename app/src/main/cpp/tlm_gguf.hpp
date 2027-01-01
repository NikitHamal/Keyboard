#pragma once
// Zero-dependency C++17 inference engine for TransliterationLM GGUF v3 models:
//   - Seq2Seq character-level encoder-decoder transformer (v11, v11_tiny, v8_compact, v7_ultra_tiny,
//     v6_pro, v5_pro, v5_tiny, a4kd, m2, v4_base) with:
//       * Layer-by-layer causal batched prefix-sorted teacher-forced scoring
//       * Batched active-beam KV-cached beam search (per-beam dynamic quantization)
//       * Zero per-call heap allocations (reusable model scratch pools)
//   - CtxScorer contextual 11-token transformer (ctx.q8_0.gguf).
//   - Hardened, bounds-checked GGUF v3 loader (zero-copy LinearI8/F32 views).
//   - Exact ONNX DynamicQuantizeLinear (u8) x symmetric int8 + FP32 matmul with:
//       * WASM SIMD128: 1x4 and 2x4 u8xi8 & f32 microkernels, SIMD quantize,
//         SIMD LayerNorm, SIMD residual add, SIMD attention V-accumulation
//       * x86 AVX2 / AVX-512: 1x4 and 2x4 madd_epi16 & FMA microkernels
//       * ARM NEON (arm64-v8a & armeabi-v7a): tiled 1x1/1x4/2x4/3x2/4x2/5x2
//         int8 microkernels (optional ARMv8.2-A vdotq_s32 via __ARM_FEATURE_DOTPROD
//         or runtime HWCAP_ASIMDDP), FP32 FMA/MLA, SIMD quantize, LayerNorm,
//         residual add, and attention V-accumulation
//       * Portable scalar fallback

#include "gguf_common.hpp"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

#if defined(__wasm_simd128__)
#include <wasm_simd128.h>
#define TLM_USE_WASM_SIMD 1
#elif defined(__AVX512F__) && defined(__AVX512BW__)
#include <immintrin.h>
#define TLM_USE_AVX512 1
#elif defined(__AVX2__)
#include <immintrin.h>
#define TLM_USE_AVX2 1
#elif defined(__ARM_NEON) && !defined(TLM_DISABLE_NEON)
#include <arm_neon.h>
#define TLM_USE_NEON 1
#if defined(__aarch64__) && !defined(__ARM_FEATURE_DOTPROD) && \
    (defined(__linux__) || defined(__ANDROID__))
#include <sys/auxv.h>
#ifndef HWCAP_ASIMDDP
#define HWCAP_ASIMDDP (1UL << 20)
#endif
#define TLM_NEON_RUNTIME_DOTPROD 1
#endif
#endif

namespace tlm_gguf {

struct CancelToken {
    const std::atomic<int64_t>* flag = nullptr;
    int64_t expected_gen = 0;

    inline bool cancelled() const noexcept {
        return flag != nullptr && flag->load(std::memory_order_acquire) != expected_gen;
    }
};

using gguf_common::GGUF_MAGIC;
using gguf_common::GGML_TYPE_F32;
using gguf_common::GGML_TYPE_F16;
using gguf_common::GGML_TYPE_I8;

using gguf_common::GGUF_TYPE_UINT32;
using gguf_common::GGUF_TYPE_INT32;
using gguf_common::GGUF_TYPE_FLOAT32;
using gguf_common::GGUF_TYPE_STRING;

// ============================================================================
// Bounds-checked GGUF v3 parser (shared via gguf_common.hpp)
// ============================================================================
using GGUFTensorInfo = gguf_common::TensorInfo;
using gguf_common::TensorInfo;
using gguf_common::AlignedByteBuffer;
using gguf_common::GGUFFile;

// ============================================================================
// Tensor views (LinearI8, LayerNorm)
// ============================================================================
struct LinearI8 : gguf_common::LinearI8Core {
    const float* bias = nullptr;  // [N]

    bool load(const GGUFFile& g, const std::string& prefix, std::string& err) {
        if (!load_core(g, prefix, 0, 0, /*require_bias=*/true, /*allow_f32=*/true, err)) {
            return false;
        }
        bias = b;
        return true;
    }
};

// ============================================================================
// SIMD vector helpers (residual add, LayerNorm, DynamicQuantizeLinear)
// ============================================================================
#if defined(TLM_USE_NEON)
using gguf_common::hsum_s32_neon;
using gguf_common::hsum_f32_neon;

inline float32x4_t neon_fma_f32(float32x4_t acc, float32x4_t a, float32x4_t b) {
#if defined(__aarch64__) || defined(__ARM_FEATURE_FMA)
    return vfmaq_f32(acc, a, b);
#else
    return vmlaq_f32(acc, a, b);
#endif
}

inline float32x4_t neon_round_even_f32(float32x4_t v) {
#if defined(__aarch64__)
    return vrndnq_f32(v);
#else
    const uint32x4_t sign_mask = vdupq_n_u32(0x80000000u);
    const float32x4_t magic_mag = vdupq_n_f32(8388608.0f); // 2^23
    const float32x4_t signed_magic = vreinterpretq_f32_u32(
        vorrq_u32(vandq_u32(vreinterpretq_u32_f32(v), sign_mask),
                  vreinterpretq_u32_f32(magic_mag)));
    const float32x4_t rounded = vsubq_f32(vaddq_f32(v, signed_magic), signed_magic);
    const uint32x4_t in_range = vcltq_f32(vabsq_f32(v), magic_mag);
    return vbslq_f32(in_range, rounded, v);
#endif
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline bool neon_has_dotprod() noexcept {
    static const bool has_dp = (getauxval(AT_HWCAP) & HWCAP_ASIMDDP) != 0;
    return has_dp;
}
#if defined(__clang__)
#define TLM_DOTPROD_ATTR __attribute__((noinline, target("dotprod")))
#else
#define TLM_DOTPROD_ATTR __attribute__((noinline, target("+dotprod")))
#endif
#endif
#endif

inline void add_inplace(float* dst, const float* src, int n) {
#if defined(TLM_USE_WASM_SIMD)
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        wasm_v128_store(dst + i, wasm_f32x4_add(wasm_v128_load(dst + i), wasm_v128_load(src + i)));
        wasm_v128_store(dst + i + 4, wasm_f32x4_add(wasm_v128_load(dst + i + 4), wasm_v128_load(src + i + 4)));
    }
    for (; i + 4 <= n; i += 4) {
        wasm_v128_store(dst + i, wasm_f32x4_add(wasm_v128_load(dst + i), wasm_v128_load(src + i)));
    }
    for (; i < n; ++i) dst[i] += src[i];
#elif defined(TLM_USE_AVX2) || defined(TLM_USE_AVX512)
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        _mm256_storeu_ps(dst + i, _mm256_add_ps(_mm256_loadu_ps(dst + i), _mm256_loadu_ps(src + i)));
    }
    for (; i < n; ++i) dst[i] += src[i];
#elif defined(TLM_USE_NEON)
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        vst1q_f32(dst + i, vaddq_f32(vld1q_f32(dst + i), vld1q_f32(src + i)));
        vst1q_f32(dst + i + 4, vaddq_f32(vld1q_f32(dst + i + 4), vld1q_f32(src + i + 4)));
    }
    for (; i + 4 <= n; i += 4) {
        vst1q_f32(dst + i, vaddq_f32(vld1q_f32(dst + i), vld1q_f32(src + i)));
    }
    for (; i < n; ++i) dst[i] += src[i];
#else
    for (int i = 0; i < n; ++i) dst[i] += src[i];
#endif
}

struct LayerNorm {
    const float* weight = nullptr;
    const float* bias = nullptr;
    int D = 0;

    bool load(const GGUFFile& g, const std::string& prefix, int expected_d, std::string& err) {
        const auto* tw = g.find(prefix + ".weight");
        const auto* tb = g.find(prefix + ".bias");
        if (!tw || !tb || tw->type != GGML_TYPE_F32 || tb->type != GGML_TYPE_F32) {
            err = "missing/invalid LayerNorm for " + prefix;
            return false;
        }
        if (static_cast<int>(tw->numel()) != expected_d || static_cast<int>(tb->numel()) != expected_d) {
            err = "LayerNorm dim mismatch for " + prefix;
            return false;
        }
        weight = reinterpret_cast<const float*>(tw->ptr);
        bias = reinterpret_cast<const float*>(tb->ptr);
        D = expected_d;
        return true;
    }

    inline void apply(const float* x, float* y) const {
#if defined(TLM_USE_WASM_SIMD)
        v128_t vs0 = wasm_f32x4_splat(0.0f), vs1 = wasm_f32x4_splat(0.0f);
        int i = 0;
        for (; i + 8 <= D; i += 8) {
            vs0 = wasm_f32x4_add(vs0, wasm_v128_load(x + i));
            vs1 = wasm_f32x4_add(vs1, wasm_v128_load(x + i + 4));
        }
        vs0 = wasm_f32x4_add(vs0, vs1);
        for (; i + 4 <= D; i += 4) vs0 = wasm_f32x4_add(vs0, wasm_v128_load(x + i));
        float sum = wasm_f32x4_extract_lane(vs0, 0) + wasm_f32x4_extract_lane(vs0, 1) +
                    wasm_f32x4_extract_lane(vs0, 2) + wasm_f32x4_extract_lane(vs0, 3);
        for (; i < D; ++i) sum += x[i];
        const float mu = sum / static_cast<float>(D);

        const v128_t vmu = wasm_f32x4_splat(mu);
        v128_t vv0 = wasm_f32x4_splat(0.0f), vv1 = wasm_f32x4_splat(0.0f);
        i = 0;
        for (; i + 8 <= D; i += 8) {
            v128_t d0 = wasm_f32x4_sub(wasm_v128_load(x + i), vmu);
            v128_t d1 = wasm_f32x4_sub(wasm_v128_load(x + i + 4), vmu);
            vv0 = wasm_f32x4_add(vv0, wasm_f32x4_mul(d0, d0));
            vv1 = wasm_f32x4_add(vv1, wasm_f32x4_mul(d1, d1));
        }
        vv0 = wasm_f32x4_add(vv0, vv1);
        for (; i + 4 <= D; i += 4) {
            v128_t d0 = wasm_f32x4_sub(wasm_v128_load(x + i), vmu);
            vv0 = wasm_f32x4_add(vv0, wasm_f32x4_mul(d0, d0));
        }
        float var = wasm_f32x4_extract_lane(vv0, 0) + wasm_f32x4_extract_lane(vv0, 1) +
                    wasm_f32x4_extract_lane(vv0, 2) + wasm_f32x4_extract_lane(vv0, 3);
        for (; i < D; ++i) { float d = x[i] - mu; var += d * d; }
        const float inv = 1.0f / std::sqrt(var / static_cast<float>(D) + 1e-5f);
        const v128_t vinv = wasm_f32x4_splat(inv);
        i = 0;
        for (; i + 4 <= D; i += 4) {
            v128_t d = wasm_f32x4_mul(wasm_f32x4_sub(wasm_v128_load(x + i), vmu), vinv);
            v128_t r = wasm_f32x4_add(wasm_f32x4_mul(d, wasm_v128_load(weight + i)), wasm_v128_load(bias + i));
            wasm_v128_store(y + i, r);
        }
        for (; i < D; ++i) y[i] = (x[i] - mu) * inv * weight[i] + bias[i];
#elif defined(TLM_USE_NEON)
        float32x4_t vs0 = vdupq_n_f32(0.0f), vs1 = vdupq_n_f32(0.0f);
        int i = 0;
        for (; i + 8 <= D; i += 8) {
            vs0 = vaddq_f32(vs0, vld1q_f32(x + i));
            vs1 = vaddq_f32(vs1, vld1q_f32(x + i + 4));
        }
        vs0 = vaddq_f32(vs0, vs1);
        for (; i + 4 <= D; i += 4) vs0 = vaddq_f32(vs0, vld1q_f32(x + i));
        float sum = hsum_f32_neon(vs0);
        for (; i < D; ++i) sum += x[i];
        const float mu = sum / static_cast<float>(D);

        const float32x4_t vmu = vdupq_n_f32(mu);
        float32x4_t vv0 = vdupq_n_f32(0.0f), vv1 = vdupq_n_f32(0.0f);
        i = 0;
        for (; i + 8 <= D; i += 8) {
            float32x4_t d0 = vsubq_f32(vld1q_f32(x + i), vmu);
            float32x4_t d1 = vsubq_f32(vld1q_f32(x + i + 4), vmu);
            vv0 = neon_fma_f32(vv0, d0, d0);
            vv1 = neon_fma_f32(vv1, d1, d1);
        }
        vv0 = vaddq_f32(vv0, vv1);
        for (; i + 4 <= D; i += 4) {
            float32x4_t d0 = vsubq_f32(vld1q_f32(x + i), vmu);
            vv0 = neon_fma_f32(vv0, d0, d0);
        }
        float var = hsum_f32_neon(vv0);
        for (; i < D; ++i) { float d = x[i] - mu; var += d * d; }
        const float inv = 1.0f / std::sqrt(var / static_cast<float>(D) + 1e-5f);
        const float32x4_t vinv = vdupq_n_f32(inv);
        i = 0;
        for (; i + 4 <= D; i += 4) {
            float32x4_t d = vmulq_f32(vsubq_f32(vld1q_f32(x + i), vmu), vinv);
            float32x4_t r = neon_fma_f32(vld1q_f32(bias + i), d, vld1q_f32(weight + i));
            vst1q_f32(y + i, r);
        }
        for (; i < D; ++i) y[i] = (x[i] - mu) * inv * weight[i] + bias[i];
#else
        float sum = 0.0f;
        for (int i = 0; i < D; ++i) sum += x[i];
        const float mu = sum / static_cast<float>(D);
        float var = 0.0f;
        for (int i = 0; i < D; ++i) {
            float d = x[i] - mu;
            var += d * d;
        }
        const float inv = 1.0f / std::sqrt(var / static_cast<float>(D) + 1e-5f);
        for (int i = 0; i < D; ++i) {
            y[i] = (x[i] - mu) * inv * weight[i] + bias[i];
        }
#endif
    }
};

// ============================================================================
// Dynamic u8 quantization stored directly as int16_t [0..255] for zero-extend SIMD dot products
// (matches ONNX DynamicQuantizeLinear bit-for-bit)
inline void quantize_u8_to_i16(const float* x, int n, int16_t* dst, float& out_scale, int32_t& out_zp) {
#if defined(TLM_USE_WASM_SIMD)
    v128_t vmn = wasm_f32x4_splat(0.0f);
    v128_t vmx = wasm_f32x4_splat(0.0f);
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        v128_t v0 = wasm_v128_load(x + i);
        v128_t v1 = wasm_v128_load(x + i + 4);
        vmn = wasm_f32x4_pmin(vmn, wasm_f32x4_pmin(v0, v1));
        vmx = wasm_f32x4_pmax(vmx, wasm_f32x4_pmax(v0, v1));
    }
    for (; i + 4 <= n; i += 4) {
        v128_t v0 = wasm_v128_load(x + i);
        vmn = wasm_f32x4_pmin(vmn, v0);
        vmx = wasm_f32x4_pmax(vmx, v0);
    }
    float mn = std::min(std::min(wasm_f32x4_extract_lane(vmn, 0), wasm_f32x4_extract_lane(vmn, 1)),
                        std::min(wasm_f32x4_extract_lane(vmn, 2), wasm_f32x4_extract_lane(vmn, 3)));
    float mx = std::max(std::max(wasm_f32x4_extract_lane(vmx, 0), wasm_f32x4_extract_lane(vmx, 1)),
                        std::max(wasm_f32x4_extract_lane(vmx, 2), wasm_f32x4_extract_lane(vmx, 3)));
    for (; i < n; ++i) {
        float v = x[i];
        if (v < mn) mn = v;
        if (v > mx) mx = v;
    }
    const float range = mx - mn;
    const float scale = range > 0.0f ? (range / 255.0f) : 1.0f;
    const float inv = 1.0f / scale;
    float zpf = std::nearbyintf(-mn * inv);
    if (zpf < 0.0f) zpf = 0.0f;
    if (zpf > 255.0f) zpf = 255.0f;
    out_scale = scale;
    out_zp = static_cast<int32_t>(zpf);

    const v128_t vinv = wasm_f32x4_splat(inv);
    const v128_t vzp = wasm_f32x4_splat(zpf);
    const v128_t v0 = wasm_f32x4_splat(0.0f);
    const v128_t v255 = wasm_f32x4_splat(255.0f);
    i = 0;
    for (; i + 8 <= n; i += 8) {
        v128_t q0 = wasm_i32x4_trunc_sat_f32x4(wasm_f32x4_pmax(v0, wasm_f32x4_pmin(v255, wasm_f32x4_add(wasm_f32x4_nearest(wasm_f32x4_mul(wasm_v128_load(x + i), vinv)), vzp))));
        v128_t q1 = wasm_i32x4_trunc_sat_f32x4(wasm_f32x4_pmax(v0, wasm_f32x4_pmin(v255, wasm_f32x4_add(wasm_f32x4_nearest(wasm_f32x4_mul(wasm_v128_load(x + i + 4), vinv)), vzp))));
        wasm_v128_store(dst + i, wasm_u16x8_narrow_i32x4(q0, q1));
    }
    for (; i < n; ++i) {
        float v = std::nearbyintf(x[i] * inv) + zpf;
        if (v < 0.0f) v = 0.0f;
        if (v > 255.0f) v = 255.0f;
        dst[i] = static_cast<int16_t>(static_cast<int32_t>(v));
    }
#elif defined(TLM_USE_NEON)
    float32x4_t vmn = vdupq_n_f32(0.0f);
    float32x4_t vmx = vdupq_n_f32(0.0f);
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        float32x4_t v0 = vld1q_f32(x + i);
        float32x4_t v1 = vld1q_f32(x + i + 4);
        vmn = vminq_f32(vmn, vminq_f32(v0, v1));
        vmx = vmaxq_f32(vmx, vmaxq_f32(v0, v1));
    }
    for (; i + 4 <= n; i += 4) {
        float32x4_t v0 = vld1q_f32(x + i);
        vmn = vminq_f32(vmn, v0);
        vmx = vmaxq_f32(vmx, v0);
    }
#if defined(__aarch64__)
    float mn = vminvq_f32(vmn);
    float mx = vmaxvq_f32(vmx);
#else
    float32x2_t mn2 = vmin_f32(vget_low_f32(vmn), vget_high_f32(vmn));
    mn2 = vpmin_f32(mn2, mn2);
    float mn = vget_lane_f32(mn2, 0);
    float32x2_t mx2 = vmax_f32(vget_low_f32(vmx), vget_high_f32(vmx));
    mx2 = vpmax_f32(mx2, mx2);
    float mx = vget_lane_f32(mx2, 0);
#endif
    for (; i < n; ++i) {
        float v = x[i];
        if (v < mn) mn = v;
        if (v > mx) mx = v;
    }
    const float range = mx - mn;
    const float scale = range > 0.0f ? (range / 255.0f) : 1.0f;
    const float inv = 1.0f / scale;
    float zpf = std::nearbyintf(-mn * inv);
    if (zpf < 0.0f) zpf = 0.0f;
    if (zpf > 255.0f) zpf = 255.0f;
    out_scale = scale;
    out_zp = static_cast<int32_t>(zpf);

    const float32x4_t vinv = vdupq_n_f32(inv);
    const float32x4_t vzp = vdupq_n_f32(zpf);
    const float32x4_t vzero = vdupq_n_f32(0.0f);
    const float32x4_t v255 = vdupq_n_f32(255.0f);
    i = 0;
    for (; i + 8 <= n; i += 8) {
        float32x4_t r0 = vaddq_f32(neon_round_even_f32(vmulq_f32(vld1q_f32(x + i), vinv)), vzp);
        float32x4_t r1 = vaddq_f32(neon_round_even_f32(vmulq_f32(vld1q_f32(x + i + 4), vinv)), vzp);
        int32x4_t q0 = vcvtq_s32_f32(vmaxq_f32(vzero, vminq_f32(v255, r0)));
        int32x4_t q1 = vcvtq_s32_f32(vmaxq_f32(vzero, vminq_f32(v255, r1)));
        vst1q_s16(dst + i, vcombine_s16(vmovn_s32(q0), vmovn_s32(q1)));
    }
    for (; i < n; ++i) {
        float v = std::nearbyintf(x[i] * inv) + zpf;
        if (v < 0.0f) v = 0.0f;
        if (v > 255.0f) v = 255.0f;
        dst[i] = static_cast<int16_t>(static_cast<int32_t>(v));
    }
#else
    float mn = 0.0f, mx = 0.0f;
    for (int i = 0; i < n; ++i) {
        float v = x[i];
        if (v < mn) mn = v;
        if (v > mx) mx = v;
    }
    const float range = mx - mn;
    const float scale = range > 0.0f ? (range / 255.0f) : 1.0f;
    const float inv = 1.0f / scale;
    float zpf = std::nearbyintf(-mn * inv);
    if (zpf < 0.0f) zpf = 0.0f;
    if (zpf > 255.0f) zpf = 255.0f;
    out_scale = scale;
    out_zp = static_cast<int32_t>(zpf);
    for (int i = 0; i < n; ++i) {
        float v = std::nearbyintf(x[i] * inv) + zpf;
        if (v < 0.0f) v = 0.0f;
        if (v > 255.0f) v = 255.0f;
        dst[i] = static_cast<int16_t>(static_cast<int32_t>(v));
    }
#endif
}

struct QuantVec {
    std::vector<int16_t> q;
    float scale = 1.0f;
    int32_t zp = 0;
    int len = 0;

    inline void quantize(const float* x, int n) {
        if (static_cast<int>(q.size()) < n) q.resize(n);
        len = n;
        quantize_u8_to_i16(x, n, q.data(), scale, zp);
    }
};

struct QuantRows {
    std::vector<int16_t> q;
    std::vector<float> scale;
    std::vector<int32_t> zp;
    int M = 0;
    int K = 0;

    inline void quantize_rows(const float* x, int rows, int cols) {
        M = rows;
        K = cols;
        if (static_cast<int>(q.size()) < rows * cols) q.resize(static_cast<size_t>(rows) * cols);
        if (static_cast<int>(scale.size()) < rows) {
            scale.resize(rows);
            zp.resize(rows);
        }
        for (int m = 0; m < rows; ++m) {
            quantize_u8_to_i16(x + static_cast<size_t>(m) * cols, cols, q.data() + static_cast<size_t>(m) * cols, scale[m], zp[m]);
        }
    }
};

// ============================================================================
// SIMD i16(0..255) x i8 & f32 dot-product microkernels (1x4, 2x4, 4x2, 1x1)
// ============================================================================
#if defined(TLM_USE_WASM_SIMD)
using gguf_common::hsum_i32x4;

inline float hsum_f32x4(v128_t v) {
    return wasm_f32x4_extract_lane(v, 0) + wasm_f32x4_extract_lane(v, 1) +
           wasm_f32x4_extract_lane(v, 2) + wasm_f32x4_extract_lane(v, 3);
}

inline void dot_i16_i8_1x4(
    const int16_t* a,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[4])
{
    v128_t c0 = wasm_i32x4_splat(0), c1 = wasm_i32x4_splat(0);
    v128_t c2 = wasm_i32x4_splat(0), c3 = wasm_i32x4_splat(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        v128_t al = wasm_v128_load(a + k);
        v128_t ah = wasm_v128_load(a + k + 8);
        v128_t vb0 = wasm_v128_load(b0 + k);
        c0 = wasm_i32x4_add(c0, wasm_i32x4_add(
            wasm_i32x4_dot_i16x8(al, wasm_i16x8_extend_low_i8x16(vb0)),
            wasm_i32x4_dot_i16x8(ah, wasm_i16x8_extend_high_i8x16(vb0))));
        v128_t vb1 = wasm_v128_load(b1 + k);
        c1 = wasm_i32x4_add(c1, wasm_i32x4_add(
            wasm_i32x4_dot_i16x8(al, wasm_i16x8_extend_low_i8x16(vb1)),
            wasm_i32x4_dot_i16x8(ah, wasm_i16x8_extend_high_i8x16(vb1))));
        v128_t vb2 = wasm_v128_load(b2 + k);
        c2 = wasm_i32x4_add(c2, wasm_i32x4_add(
            wasm_i32x4_dot_i16x8(al, wasm_i16x8_extend_low_i8x16(vb2)),
            wasm_i32x4_dot_i16x8(ah, wasm_i16x8_extend_high_i8x16(vb2))));
        v128_t vb3 = wasm_v128_load(b3 + k);
        c3 = wasm_i32x4_add(c3, wasm_i32x4_add(
            wasm_i32x4_dot_i16x8(al, wasm_i16x8_extend_low_i8x16(vb3)),
            wasm_i32x4_dot_i16x8(ah, wasm_i16x8_extend_high_i8x16(vb3))));
    }
    int32_t s0 = hsum_i32x4(c0), s1 = hsum_i32x4(c1), s2 = hsum_i32x4(c2), s3 = hsum_i32x4(c3);
    for (; k < K; ++k) {
        int32_t ak = a[k];
        s0 += ak * b0[k]; s1 += ak * b1[k]; s2 += ak * b2[k]; s3 += ak * b3[k];
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}

inline void dot_i16_i8_2x4(
    const int16_t* a0, const int16_t* a1,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[2][4])
{
    v128_t c00 = wasm_i32x4_splat(0), c01 = wasm_i32x4_splat(0), c02 = wasm_i32x4_splat(0), c03 = wasm_i32x4_splat(0);
    v128_t c10 = wasm_i32x4_splat(0), c11 = wasm_i32x4_splat(0), c12 = wasm_i32x4_splat(0), c13 = wasm_i32x4_splat(0);
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        v128_t va0 = wasm_v128_load(a0 + k);
        v128_t va1 = wasm_v128_load(a1 + k);
        v128_t vb0 = wasm_i16x8_load8x8(b0 + k);
        c00 = wasm_i32x4_add(c00, wasm_i32x4_dot_i16x8(va0, vb0));
        c10 = wasm_i32x4_add(c10, wasm_i32x4_dot_i16x8(va1, vb0));
        v128_t vb1 = wasm_i16x8_load8x8(b1 + k);
        c01 = wasm_i32x4_add(c01, wasm_i32x4_dot_i16x8(va0, vb1));
        c11 = wasm_i32x4_add(c11, wasm_i32x4_dot_i16x8(va1, vb1));
        v128_t vb2 = wasm_i16x8_load8x8(b2 + k);
        c02 = wasm_i32x4_add(c02, wasm_i32x4_dot_i16x8(va0, vb2));
        c12 = wasm_i32x4_add(c12, wasm_i32x4_dot_i16x8(va1, vb2));
        v128_t vb3 = wasm_i16x8_load8x8(b3 + k);
        c03 = wasm_i32x4_add(c03, wasm_i32x4_dot_i16x8(va0, vb3));
        c13 = wasm_i32x4_add(c13, wasm_i32x4_dot_i16x8(va1, vb3));
    }
    const int16_t* as[2] = {a0, a1};
    const int8_t* bs[4] = {b0, b1, b2, b3};
    v128_t cs[2][4] = {{c00, c01, c02, c03}, {c10, c11, c12, c13}};
    for (int r = 0; r < 2; ++r)
        for (int c = 0; c < 4; ++c) {
            int32_t s = hsum_i32x4(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

// 4 rows of A x 2 rows of B: 11 live XMM regs (zero spills), 4 MACs per weight byte!
inline void dot_i16_i8_4x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[4][2])
{
    v128_t c00 = wasm_i32x4_splat(0), c01 = wasm_i32x4_splat(0);
    v128_t c10 = wasm_i32x4_splat(0), c11 = wasm_i32x4_splat(0);
    v128_t c20 = wasm_i32x4_splat(0), c21 = wasm_i32x4_splat(0);
    v128_t c30 = wasm_i32x4_splat(0), c31 = wasm_i32x4_splat(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        v128_t vb0 = wasm_i16x8_load8x8(b0 + k);
        v128_t vb1 = wasm_i16x8_load8x8(b1 + k);
        v128_t va = wasm_v128_load(a0 + k);
        c00 = wasm_i32x4_add(c00, wasm_i32x4_dot_i16x8(va, vb0));
        c01 = wasm_i32x4_add(c01, wasm_i32x4_dot_i16x8(va, vb1));
        va = wasm_v128_load(a1 + k);
        c10 = wasm_i32x4_add(c10, wasm_i32x4_dot_i16x8(va, vb0));
        c11 = wasm_i32x4_add(c11, wasm_i32x4_dot_i16x8(va, vb1));
        va = wasm_v128_load(a2 + k);
        c20 = wasm_i32x4_add(c20, wasm_i32x4_dot_i16x8(va, vb0));
        c21 = wasm_i32x4_add(c21, wasm_i32x4_dot_i16x8(va, vb1));
        va = wasm_v128_load(a3 + k);
        c30 = wasm_i32x4_add(c30, wasm_i32x4_dot_i16x8(va, vb0));
        c31 = wasm_i32x4_add(c31, wasm_i32x4_dot_i16x8(va, vb1));

        vb0 = wasm_i16x8_load8x8(b0 + k + 8);
        vb1 = wasm_i16x8_load8x8(b1 + k + 8);
        va = wasm_v128_load(a0 + k + 8);
        c00 = wasm_i32x4_add(c00, wasm_i32x4_dot_i16x8(va, vb0));
        c01 = wasm_i32x4_add(c01, wasm_i32x4_dot_i16x8(va, vb1));
        va = wasm_v128_load(a1 + k + 8);
        c10 = wasm_i32x4_add(c10, wasm_i32x4_dot_i16x8(va, vb0));
        c11 = wasm_i32x4_add(c11, wasm_i32x4_dot_i16x8(va, vb1));
        va = wasm_v128_load(a2 + k + 8);
        c20 = wasm_i32x4_add(c20, wasm_i32x4_dot_i16x8(va, vb0));
        c21 = wasm_i32x4_add(c21, wasm_i32x4_dot_i16x8(va, vb1));
        va = wasm_v128_load(a3 + k + 8);
        c30 = wasm_i32x4_add(c30, wasm_i32x4_dot_i16x8(va, vb0));
        c31 = wasm_i32x4_add(c31, wasm_i32x4_dot_i16x8(va, vb1));
    }
    for (; k + 8 <= K; k += 8) {
        v128_t vb0 = wasm_i16x8_load8x8(b0 + k);
        v128_t vb1 = wasm_i16x8_load8x8(b1 + k);
        v128_t va = wasm_v128_load(a0 + k);
        c00 = wasm_i32x4_add(c00, wasm_i32x4_dot_i16x8(va, vb0));
        c01 = wasm_i32x4_add(c01, wasm_i32x4_dot_i16x8(va, vb1));
        va = wasm_v128_load(a1 + k);
        c10 = wasm_i32x4_add(c10, wasm_i32x4_dot_i16x8(va, vb0));
        c11 = wasm_i32x4_add(c11, wasm_i32x4_dot_i16x8(va, vb1));
        va = wasm_v128_load(a2 + k);
        c20 = wasm_i32x4_add(c20, wasm_i32x4_dot_i16x8(va, vb0));
        c21 = wasm_i32x4_add(c21, wasm_i32x4_dot_i16x8(va, vb1));
        va = wasm_v128_load(a3 + k);
        c30 = wasm_i32x4_add(c30, wasm_i32x4_dot_i16x8(va, vb0));
        c31 = wasm_i32x4_add(c31, wasm_i32x4_dot_i16x8(va, vb1));
    }
    const int16_t* as[4] = {a0, a1, a2, a3};
    const int8_t* bs[2] = {b0, b1};
    v128_t cs[4][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}};
    for (int r = 0; r < 4; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_i32x4(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

inline void dot_i16_i8_3x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[3][2])
{
    v128_t c00 = wasm_i32x4_splat(0), c01 = wasm_i32x4_splat(0);
    v128_t c10 = wasm_i32x4_splat(0), c11 = wasm_i32x4_splat(0);
    v128_t c20 = wasm_i32x4_splat(0), c21 = wasm_i32x4_splat(0);
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        v128_t vb0 = wasm_i16x8_load8x8(b0 + k);
        v128_t vb1 = wasm_i16x8_load8x8(b1 + k);
        v128_t va0 = wasm_v128_load(a0 + k);
        c00 = wasm_i32x4_add(c00, wasm_i32x4_dot_i16x8(va0, vb0));
        c01 = wasm_i32x4_add(c01, wasm_i32x4_dot_i16x8(va0, vb1));
        v128_t va1 = wasm_v128_load(a1 + k);
        c10 = wasm_i32x4_add(c10, wasm_i32x4_dot_i16x8(va1, vb0));
        c11 = wasm_i32x4_add(c11, wasm_i32x4_dot_i16x8(va1, vb1));
        v128_t va2 = wasm_v128_load(a2 + k);
        c20 = wasm_i32x4_add(c20, wasm_i32x4_dot_i16x8(va2, vb0));
        c21 = wasm_i32x4_add(c21, wasm_i32x4_dot_i16x8(va2, vb1));
    }
    const int16_t* as[3] = {a0, a1, a2};
    const int8_t* bs[2] = {b0, b1};
    v128_t cs[3][2] = {{c00, c01}, {c10, c11}, {c20, c21}};
    for (int r = 0; r < 3; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_i32x4(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

// 5 rows of A x 2 rows of B: 13 live XMM regs (zero spills), single weight pass for beam K=5!
inline void dot_i16_i8_5x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3, const int16_t* a4,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[5][2])
{
    v128_t c00 = wasm_i32x4_splat(0), c01 = wasm_i32x4_splat(0);
    v128_t c10 = wasm_i32x4_splat(0), c11 = wasm_i32x4_splat(0);
    v128_t c20 = wasm_i32x4_splat(0), c21 = wasm_i32x4_splat(0);
    v128_t c30 = wasm_i32x4_splat(0), c31 = wasm_i32x4_splat(0);
    v128_t c40 = wasm_i32x4_splat(0), c41 = wasm_i32x4_splat(0);
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        v128_t vb0 = wasm_i16x8_load8x8(b0 + k);
        v128_t vb1 = wasm_i16x8_load8x8(b1 + k);
        v128_t va0 = wasm_v128_load(a0 + k);
        c00 = wasm_i32x4_add(c00, wasm_i32x4_dot_i16x8(va0, vb0));
        c01 = wasm_i32x4_add(c01, wasm_i32x4_dot_i16x8(va0, vb1));
        v128_t va1 = wasm_v128_load(a1 + k);
        c10 = wasm_i32x4_add(c10, wasm_i32x4_dot_i16x8(va1, vb0));
        c11 = wasm_i32x4_add(c11, wasm_i32x4_dot_i16x8(va1, vb1));
        v128_t va2 = wasm_v128_load(a2 + k);
        c20 = wasm_i32x4_add(c20, wasm_i32x4_dot_i16x8(va2, vb0));
        c21 = wasm_i32x4_add(c21, wasm_i32x4_dot_i16x8(va2, vb1));
        v128_t va3 = wasm_v128_load(a3 + k);
        c30 = wasm_i32x4_add(c30, wasm_i32x4_dot_i16x8(va3, vb0));
        c31 = wasm_i32x4_add(c31, wasm_i32x4_dot_i16x8(va3, vb1));
        v128_t va4 = wasm_v128_load(a4 + k);
        c40 = wasm_i32x4_add(c40, wasm_i32x4_dot_i16x8(va4, vb0));
        c41 = wasm_i32x4_add(c41, wasm_i32x4_dot_i16x8(va4, vb1));
    }
    const int16_t* as[5] = {a0, a1, a2, a3, a4};
    const int8_t* bs[2] = {b0, b1};
    v128_t cs[5][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}, {c40, c41}};
    for (int r = 0; r < 5; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_i32x4(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

inline int32_t dot_i16_i8_1x1(const int16_t* a, const int8_t* b, int K) {
    v128_t c0 = wasm_i32x4_splat(0), c1 = wasm_i32x4_splat(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        v128_t vb = wasm_v128_load(b + k);
        c0 = wasm_i32x4_add(c0, wasm_i32x4_dot_i16x8(wasm_v128_load(a + k), wasm_i16x8_extend_low_i8x16(vb)));
        c1 = wasm_i32x4_add(c1, wasm_i32x4_dot_i16x8(wasm_v128_load(a + k + 8), wasm_i16x8_extend_high_i8x16(vb)));
    }
    int32_t s = hsum_i32x4(wasm_i32x4_add(c0, c1));
    for (; k < K; ++k) s += static_cast<int32_t>(a[k]) * static_cast<int32_t>(b[k]);
    return s;
}

inline float dot_f32(const float* a, const float* b, int n) {
    v128_t acc0 = wasm_f32x4_splat(0.0f), acc1 = wasm_f32x4_splat(0.0f);
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        acc0 = wasm_f32x4_add(acc0, wasm_f32x4_mul(wasm_v128_load(a + i), wasm_v128_load(b + i)));
        acc1 = wasm_f32x4_add(acc1, wasm_f32x4_mul(wasm_v128_load(a + i + 4), wasm_v128_load(b + i + 4)));
    }
    acc0 = wasm_f32x4_add(acc0, acc1);
    for (; i + 4 <= n; i += 4) {
        acc0 = wasm_f32x4_add(acc0, wasm_f32x4_mul(wasm_v128_load(a + i), wasm_v128_load(b + i)));
    }
    float s = hsum_f32x4(acc0);
    for (; i < n; ++i) s += a[i] * b[i];
    return s;
}

inline void dot_f32_1x4(
    const float* a,
    const float* b0, const float* b1, const float* b2, const float* b3,
    int K, float out[4])
{
    v128_t c0 = wasm_f32x4_splat(0.0f), c1 = wasm_f32x4_splat(0.0f);
    v128_t c2 = wasm_f32x4_splat(0.0f), c3 = wasm_f32x4_splat(0.0f);
    int k = 0;
    for (; k + 4 <= K; k += 4) {
        v128_t va = wasm_v128_load(a + k);
        c0 = wasm_f32x4_add(c0, wasm_f32x4_mul(va, wasm_v128_load(b0 + k)));
        c1 = wasm_f32x4_add(c1, wasm_f32x4_mul(va, wasm_v128_load(b1 + k)));
        c2 = wasm_f32x4_add(c2, wasm_f32x4_mul(va, wasm_v128_load(b2 + k)));
        c3 = wasm_f32x4_add(c3, wasm_f32x4_mul(va, wasm_v128_load(b3 + k)));
    }
    float s0 = hsum_f32x4(c0), s1 = hsum_f32x4(c1), s2 = hsum_f32x4(c2), s3 = hsum_f32x4(c3);
    for (; k < K; ++k) {
        float ak = a[k];
        s0 += ak * b0[k]; s1 += ak * b1[k]; s2 += ak * b2[k]; s3 += ak * b3[k];
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}

inline void dot_f32_2x4(
    const float* a0, const float* a1,
    const float* b0, const float* b1, const float* b2, const float* b3,
    int K, float out[2][4])
{
    v128_t c00 = wasm_f32x4_splat(0.0f), c01 = wasm_f32x4_splat(0.0f), c02 = wasm_f32x4_splat(0.0f), c03 = wasm_f32x4_splat(0.0f);
    v128_t c10 = wasm_f32x4_splat(0.0f), c11 = wasm_f32x4_splat(0.0f), c12 = wasm_f32x4_splat(0.0f), c13 = wasm_f32x4_splat(0.0f);
    int k = 0;
    for (; k + 4 <= K; k += 4) {
        v128_t va0 = wasm_v128_load(a0 + k), va1 = wasm_v128_load(a1 + k);
        v128_t vb0 = wasm_v128_load(b0 + k);
        c00 = wasm_f32x4_add(c00, wasm_f32x4_mul(va0, vb0));
        c10 = wasm_f32x4_add(c10, wasm_f32x4_mul(va1, vb0));
        v128_t vb1 = wasm_v128_load(b1 + k);
        c01 = wasm_f32x4_add(c01, wasm_f32x4_mul(va0, vb1));
        c11 = wasm_f32x4_add(c11, wasm_f32x4_mul(va1, vb1));
        v128_t vb2 = wasm_v128_load(b2 + k);
        c02 = wasm_f32x4_add(c02, wasm_f32x4_mul(va0, vb2));
        c12 = wasm_f32x4_add(c12, wasm_f32x4_mul(va1, vb2));
        v128_t vb3 = wasm_v128_load(b3 + k);
        c03 = wasm_f32x4_add(c03, wasm_f32x4_mul(va0, vb3));
        c13 = wasm_f32x4_add(c13, wasm_f32x4_mul(va1, vb3));
    }
    const float* as[2] = {a0, a1};
    const float* bs[4] = {b0, b1, b2, b3};
    v128_t cs[2][4] = {{c00, c01, c02, c03}, {c10, c11, c12, c13}};
    for (int r = 0; r < 2; ++r)
        for (int c = 0; c < 4; ++c) {
            float s = hsum_f32x4(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += as[r][kk] * bs[c][kk];
            out[r][c] = s;
        }
}

#elif defined(TLM_USE_AVX2) || defined(TLM_USE_AVX512)
using gguf_common::hsum_epi32_256;
using gguf_common::hsum_ps_256;

inline void dot_i16_i8_1x4(
    const int16_t* a,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[4])
{
    __m256i c0 = _mm256_setzero_si256(), c1 = _mm256_setzero_si256();
    __m256i c2 = _mm256_setzero_si256(), c3 = _mm256_setzero_si256();
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a + k));
        c0 = _mm256_add_epi32(c0, _mm256_madd_epi16(va, _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b0 + k)))));
        c1 = _mm256_add_epi32(c1, _mm256_madd_epi16(va, _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b1 + k)))));
        c2 = _mm256_add_epi32(c2, _mm256_madd_epi16(va, _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b2 + k)))));
        c3 = _mm256_add_epi32(c3, _mm256_madd_epi16(va, _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b3 + k)))));
    }
    int32_t s0 = hsum_epi32_256(c0), s1 = hsum_epi32_256(c1), s2 = hsum_epi32_256(c2), s3 = hsum_epi32_256(c3);
    for (; k < K; ++k) {
        int32_t ak = a[k];
        s0 += ak * b0[k]; s1 += ak * b1[k]; s2 += ak * b2[k]; s3 += ak * b3[k];
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}

inline void dot_i16_i8_2x4(
    const int16_t* a0, const int16_t* a1,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[2][4])
{
    __m256i c00 = _mm256_setzero_si256(), c01 = _mm256_setzero_si256(), c02 = _mm256_setzero_si256(), c03 = _mm256_setzero_si256();
    __m256i c10 = _mm256_setzero_si256(), c11 = _mm256_setzero_si256(), c12 = _mm256_setzero_si256(), c13 = _mm256_setzero_si256();
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        __m256i va0 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a0 + k));
        __m256i va1 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a1 + k));
        __m256i vb0 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b0 + k)));
        c00 = _mm256_add_epi32(c00, _mm256_madd_epi16(va0, vb0));
        c10 = _mm256_add_epi32(c10, _mm256_madd_epi16(va1, vb0));
        __m256i vb1 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b1 + k)));
        c01 = _mm256_add_epi32(c01, _mm256_madd_epi16(va0, vb1));
        c11 = _mm256_add_epi32(c11, _mm256_madd_epi16(va1, vb1));
        __m256i vb2 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b2 + k)));
        c02 = _mm256_add_epi32(c02, _mm256_madd_epi16(va0, vb2));
        c12 = _mm256_add_epi32(c12, _mm256_madd_epi16(va1, vb2));
        __m256i vb3 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b3 + k)));
        c03 = _mm256_add_epi32(c03, _mm256_madd_epi16(va0, vb3));
        c13 = _mm256_add_epi32(c13, _mm256_madd_epi16(va1, vb3));
    }
    const int16_t* as[2] = {a0, a1};
    const int8_t* bs[4] = {b0, b1, b2, b3};
    __m256i cs[2][4] = {{c00, c01, c02, c03}, {c10, c11, c12, c13}};
    for (int r = 0; r < 2; ++r)
        for (int c = 0; c < 4; ++c) {
            int32_t s = hsum_epi32_256(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

inline void dot_i16_i8_4x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[4][2])
{
    __m256i c00 = _mm256_setzero_si256(), c01 = _mm256_setzero_si256();
    __m256i c10 = _mm256_setzero_si256(), c11 = _mm256_setzero_si256();
    __m256i c20 = _mm256_setzero_si256(), c21 = _mm256_setzero_si256();
    __m256i c30 = _mm256_setzero_si256(), c31 = _mm256_setzero_si256();
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        __m256i vb0 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b0 + k)));
        __m256i vb1 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b1 + k)));
        __m256i va0 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a0 + k));
        c00 = _mm256_add_epi32(c00, _mm256_madd_epi16(va0, vb0));
        c01 = _mm256_add_epi32(c01, _mm256_madd_epi16(va0, vb1));
        __m256i va1 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a1 + k));
        c10 = _mm256_add_epi32(c10, _mm256_madd_epi16(va1, vb0));
        c11 = _mm256_add_epi32(c11, _mm256_madd_epi16(va1, vb1));
        __m256i va2 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a2 + k));
        c20 = _mm256_add_epi32(c20, _mm256_madd_epi16(va2, vb0));
        c21 = _mm256_add_epi32(c21, _mm256_madd_epi16(va2, vb1));
        __m256i va3 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a3 + k));
        c30 = _mm256_add_epi32(c30, _mm256_madd_epi16(va3, vb0));
        c31 = _mm256_add_epi32(c31, _mm256_madd_epi16(va3, vb1));
    }
    const int16_t* as[4] = {a0, a1, a2, a3};
    const int8_t* bs[2] = {b0, b1};
    __m256i cs[4][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}};
    for (int r = 0; r < 4; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_epi32_256(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

inline void dot_i16_i8_3x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2,
    const int8_t* b0, const int8_t* b1, int K, int32_t out[3][2])
{
    int32_t tmp[4][2];
    dot_i16_i8_4x2(a0, a1, a2, a2, b0, b1, K, tmp);
    for (int r = 0; r < 3; ++r) { out[r][0] = tmp[r][0]; out[r][1] = tmp[r][1]; }
}
inline void dot_i16_i8_5x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3, const int16_t* a4,
    const int8_t* b0, const int8_t* b1, int K, int32_t out[5][2])
{
    int32_t tmp[4][2];
    dot_i16_i8_4x2(a0, a1, a2, a3, b0, b1, K, tmp);
    for (int r = 0; r < 4; ++r) { out[r][0] = tmp[r][0]; out[r][1] = tmp[r][1]; }
    out[4][0] = 0; out[4][1] = 0;
    for (int k = 0; k < K; ++k) { out[4][0] += a4[k] * b0[k]; out[4][1] += a4[k] * b1[k]; }
}
inline int32_t dot_i16_i8_1x1(const int16_t* a, const int8_t* b, int K) {
    __m256i acc = _mm256_setzero_si256();
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        acc = _mm256_add_epi32(acc, _mm256_madd_epi16(
            _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a + k)),
            _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b + k)))));
    }
    int32_t s = hsum_epi32_256(acc);
    for (; k < K; ++k) s += static_cast<int32_t>(a[k]) * static_cast<int32_t>(b[k]);
    return s;
}

inline float dot_f32(const float* a, const float* b, int n) {
    __m256 acc = _mm256_setzero_ps();
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        acc = _mm256_fmadd_ps(_mm256_loadu_ps(a + i), _mm256_loadu_ps(b + i), acc);
    }
    float res = hsum_ps_256(acc);
    for (; i < n; ++i) res += a[i] * b[i];
    return res;
}

inline void dot_f32_1x4(
    const float* a,
    const float* b0, const float* b1, const float* b2, const float* b3,
    int K, float out[4])
{
    __m256 c0 = _mm256_setzero_ps(), c1 = _mm256_setzero_ps();
    __m256 c2 = _mm256_setzero_ps(), c3 = _mm256_setzero_ps();
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        __m256 va = _mm256_loadu_ps(a + k);
        c0 = _mm256_fmadd_ps(va, _mm256_loadu_ps(b0 + k), c0);
        c1 = _mm256_fmadd_ps(va, _mm256_loadu_ps(b1 + k), c1);
        c2 = _mm256_fmadd_ps(va, _mm256_loadu_ps(b2 + k), c2);
        c3 = _mm256_fmadd_ps(va, _mm256_loadu_ps(b3 + k), c3);
    }
    float s0 = hsum_ps_256(c0), s1 = hsum_ps_256(c1), s2 = hsum_ps_256(c2), s3 = hsum_ps_256(c3);
    for (; k < K; ++k) {
        float ak = a[k];
        s0 += ak * b0[k]; s1 += ak * b1[k]; s2 += ak * b2[k]; s3 += ak * b3[k];
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}

inline void dot_f32_2x4(
    const float* a0, const float* a1,
    const float* b0, const float* b1, const float* b2, const float* b3,
    int K, float out[2][4])
{
    __m256 c00 = _mm256_setzero_ps(), c01 = _mm256_setzero_ps(), c02 = _mm256_setzero_ps(), c03 = _mm256_setzero_ps();
    __m256 c10 = _mm256_setzero_ps(), c11 = _mm256_setzero_ps(), c12 = _mm256_setzero_ps(), c13 = _mm256_setzero_ps();
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        __m256 va0 = _mm256_loadu_ps(a0 + k), va1 = _mm256_loadu_ps(a1 + k);
        __m256 vb0 = _mm256_loadu_ps(b0 + k);
        c00 = _mm256_fmadd_ps(va0, vb0, c00); c10 = _mm256_fmadd_ps(va1, vb0, c10);
        __m256 vb1 = _mm256_loadu_ps(b1 + k);
        c01 = _mm256_fmadd_ps(va0, vb1, c01); c11 = _mm256_fmadd_ps(va1, vb1, c11);
        __m256 vb2 = _mm256_loadu_ps(b2 + k);
        c02 = _mm256_fmadd_ps(va0, vb2, c02); c12 = _mm256_fmadd_ps(va1, vb2, c12);
        __m256 vb3 = _mm256_loadu_ps(b3 + k);
        c03 = _mm256_fmadd_ps(va0, vb3, c03); c13 = _mm256_fmadd_ps(va1, vb3, c13);
    }
    const float* as[2] = {a0, a1};
    const float* bs[4] = {b0, b1, b2, b3};
    __m256 cs[2][4] = {{c00, c01, c02, c03}, {c10, c11, c12, c13}};
    for (int r = 0; r < 2; ++r)
        for (int c = 0; c < 4; ++c) {
            float s = hsum_ps_256(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += as[r][kk] * bs[c][kk];
            out[r][c] = s;
        }
}

#elif defined(TLM_USE_NEON)
#if defined(__ARM_FEATURE_DOTPROD) || defined(TLM_NEON_RUNTIME_DOTPROD)
inline int8x16_t neon_pack_i16_to_s8_bias128(const int16_t* a, uint8x16_t v128) {
    uint8x8_t lo = vmovn_u16(vreinterpretq_u16_s16(vld1q_s16(a)));
    uint8x8_t hi = vmovn_u16(vreinterpretq_u16_s16(vld1q_s16(a + 8)));
    return vreinterpretq_s8_u8(veorq_u8(vcombine_u8(lo, hi), v128));
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline TLM_DOTPROD_ATTR int32_t dot_i16_i8_1x1_dotprod(const int16_t* a, const int8_t* b, int K)
#else
inline int32_t dot_i16_i8_1x1(const int16_t* a, const int8_t* b, int K)
#endif
{
    const uint8x16_t v128 = vdupq_n_u8(0x80u);
    const int8x16_t vones = vdupq_n_s8(1);
    int32x4_t c0 = vdupq_n_s32(0), sb = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t va = neon_pack_i16_to_s8_bias128(a + k, v128);
        int8x16_t vb = vld1q_s8(b + k);
        c0 = vdotq_s32(c0, va, vb);
        sb = vdotq_s32(sb, vones, vb);
    }
    int32_t s = hsum_s32_neon(c0) + (hsum_s32_neon(sb) << 7);
    for (; k < K; ++k) s += static_cast<int32_t>(a[k]) * static_cast<int32_t>(b[k]);
    return s;
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline TLM_DOTPROD_ATTR void dot_i16_i8_1x4_dotprod(
#else
inline void dot_i16_i8_1x4(
#endif
    const int16_t* a,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[4])
{
    const uint8x16_t v128 = vdupq_n_u8(0x80u);
    const int8x16_t vones = vdupq_n_s8(1);
    int32x4_t c0 = vdupq_n_s32(0), c1 = vdupq_n_s32(0), c2 = vdupq_n_s32(0), c3 = vdupq_n_s32(0);
    int32x4_t sb0 = vdupq_n_s32(0), sb1 = vdupq_n_s32(0), sb2 = vdupq_n_s32(0), sb3 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t va = neon_pack_i16_to_s8_bias128(a + k, v128);
        int8x16_t vb0 = vld1q_s8(b0 + k);
        c0 = vdotq_s32(c0, va, vb0); sb0 = vdotq_s32(sb0, vones, vb0);
        int8x16_t vb1 = vld1q_s8(b1 + k);
        c1 = vdotq_s32(c1, va, vb1); sb1 = vdotq_s32(sb1, vones, vb1);
        int8x16_t vb2 = vld1q_s8(b2 + k);
        c2 = vdotq_s32(c2, va, vb2); sb2 = vdotq_s32(sb2, vones, vb2);
        int8x16_t vb3 = vld1q_s8(b3 + k);
        c3 = vdotq_s32(c3, va, vb3); sb3 = vdotq_s32(sb3, vones, vb3);
    }
    int32_t s0 = hsum_s32_neon(c0) + (hsum_s32_neon(sb0) << 7);
    int32_t s1 = hsum_s32_neon(c1) + (hsum_s32_neon(sb1) << 7);
    int32_t s2 = hsum_s32_neon(c2) + (hsum_s32_neon(sb2) << 7);
    int32_t s3 = hsum_s32_neon(c3) + (hsum_s32_neon(sb3) << 7);
    for (; k < K; ++k) {
        int32_t ak = a[k];
        s0 += ak * b0[k]; s1 += ak * b1[k]; s2 += ak * b2[k]; s3 += ak * b3[k];
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline TLM_DOTPROD_ATTR void dot_i16_i8_2x4_dotprod(
#else
inline void dot_i16_i8_2x4(
#endif
    const int16_t* a0, const int16_t* a1,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[2][4])
{
    const uint8x16_t v128 = vdupq_n_u8(0x80u);
    const int8x16_t vones = vdupq_n_s8(1);
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0), c02 = vdupq_n_s32(0), c03 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0), c12 = vdupq_n_s32(0), c13 = vdupq_n_s32(0);
    int32x4_t sb0 = vdupq_n_s32(0), sb1 = vdupq_n_s32(0), sb2 = vdupq_n_s32(0), sb3 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t va0 = neon_pack_i16_to_s8_bias128(a0 + k, v128);
        int8x16_t va1 = neon_pack_i16_to_s8_bias128(a1 + k, v128);
        int8x16_t vb0 = vld1q_s8(b0 + k);
        c00 = vdotq_s32(c00, va0, vb0); c10 = vdotq_s32(c10, va1, vb0); sb0 = vdotq_s32(sb0, vones, vb0);
        int8x16_t vb1 = vld1q_s8(b1 + k);
        c01 = vdotq_s32(c01, va0, vb1); c11 = vdotq_s32(c11, va1, vb1); sb1 = vdotq_s32(sb1, vones, vb1);
        int8x16_t vb2 = vld1q_s8(b2 + k);
        c02 = vdotq_s32(c02, va0, vb2); c12 = vdotq_s32(c12, va1, vb2); sb2 = vdotq_s32(sb2, vones, vb2);
        int8x16_t vb3 = vld1q_s8(b3 + k);
        c03 = vdotq_s32(c03, va0, vb3); c13 = vdotq_s32(c13, va1, vb3); sb3 = vdotq_s32(sb3, vones, vb3);
    }
    const int32_t bias[4] = {
        hsum_s32_neon(sb0) << 7, hsum_s32_neon(sb1) << 7,
        hsum_s32_neon(sb2) << 7, hsum_s32_neon(sb3) << 7
    };
    const int16_t* as[2] = {a0, a1};
    const int8_t* bs[4] = {b0, b1, b2, b3};
    int32x4_t cs[2][4] = {{c00, c01, c02, c03}, {c10, c11, c12, c13}};
    for (int r = 0; r < 2; ++r)
        for (int c = 0; c < 4; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]) + bias[c];
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline TLM_DOTPROD_ATTR void dot_i16_i8_3x2_dotprod(
#else
inline void dot_i16_i8_3x2(
#endif
    const int16_t* a0, const int16_t* a1, const int16_t* a2,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[3][2])
{
    const uint8x16_t v128 = vdupq_n_u8(0x80u);
    const int8x16_t vones = vdupq_n_s8(1);
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
    int32x4_t sb0 = vdupq_n_s32(0), sb1 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t vb0 = vld1q_s8(b0 + k);
        int8x16_t vb1 = vld1q_s8(b1 + k);
        sb0 = vdotq_s32(sb0, vones, vb0);
        sb1 = vdotq_s32(sb1, vones, vb1);
        int8x16_t va = neon_pack_i16_to_s8_bias128(a0 + k, v128);
        c00 = vdotq_s32(c00, va, vb0); c01 = vdotq_s32(c01, va, vb1);
        va = neon_pack_i16_to_s8_bias128(a1 + k, v128);
        c10 = vdotq_s32(c10, va, vb0); c11 = vdotq_s32(c11, va, vb1);
        va = neon_pack_i16_to_s8_bias128(a2 + k, v128);
        c20 = vdotq_s32(c20, va, vb0); c21 = vdotq_s32(c21, va, vb1);
    }
    const int32_t bias[2] = {hsum_s32_neon(sb0) << 7, hsum_s32_neon(sb1) << 7};
    const int16_t* as[3] = {a0, a1, a2};
    const int8_t* bs[2] = {b0, b1};
    int32x4_t cs[3][2] = {{c00, c01}, {c10, c11}, {c20, c21}};
    for (int r = 0; r < 3; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]) + bias[c];
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline TLM_DOTPROD_ATTR void dot_i16_i8_4x2_dotprod(
#else
inline void dot_i16_i8_4x2(
#endif
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[4][2])
{
    const uint8x16_t v128 = vdupq_n_u8(0x80u);
    const int8x16_t vones = vdupq_n_s8(1);
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
    int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0);
    int32x4_t sb0 = vdupq_n_s32(0), sb1 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t vb0 = vld1q_s8(b0 + k);
        int8x16_t vb1 = vld1q_s8(b1 + k);
        sb0 = vdotq_s32(sb0, vones, vb0);
        sb1 = vdotq_s32(sb1, vones, vb1);
        int8x16_t va = neon_pack_i16_to_s8_bias128(a0 + k, v128);
        c00 = vdotq_s32(c00, va, vb0); c01 = vdotq_s32(c01, va, vb1);
        va = neon_pack_i16_to_s8_bias128(a1 + k, v128);
        c10 = vdotq_s32(c10, va, vb0); c11 = vdotq_s32(c11, va, vb1);
        va = neon_pack_i16_to_s8_bias128(a2 + k, v128);
        c20 = vdotq_s32(c20, va, vb0); c21 = vdotq_s32(c21, va, vb1);
        va = neon_pack_i16_to_s8_bias128(a3 + k, v128);
        c30 = vdotq_s32(c30, va, vb0); c31 = vdotq_s32(c31, va, vb1);
    }
    const int32_t bias[2] = {hsum_s32_neon(sb0) << 7, hsum_s32_neon(sb1) << 7};
    const int16_t* as[4] = {a0, a1, a2, a3};
    const int8_t* bs[2] = {b0, b1};
    int32x4_t cs[4][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}};
    for (int r = 0; r < 4; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]) + bias[c];
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline TLM_DOTPROD_ATTR void dot_i16_i8_5x2_dotprod(
#else
inline void dot_i16_i8_5x2(
#endif
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3, const int16_t* a4,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[5][2])
{
    const uint8x16_t v128 = vdupq_n_u8(0x80u);
    const int8x16_t vones = vdupq_n_s8(1);
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
    int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0);
    int32x4_t c40 = vdupq_n_s32(0), c41 = vdupq_n_s32(0);
    int32x4_t sb0 = vdupq_n_s32(0), sb1 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t vb0 = vld1q_s8(b0 + k);
        int8x16_t vb1 = vld1q_s8(b1 + k);
        sb0 = vdotq_s32(sb0, vones, vb0);
        sb1 = vdotq_s32(sb1, vones, vb1);
        int8x16_t va = neon_pack_i16_to_s8_bias128(a0 + k, v128);
        c00 = vdotq_s32(c00, va, vb0); c01 = vdotq_s32(c01, va, vb1);
        va = neon_pack_i16_to_s8_bias128(a1 + k, v128);
        c10 = vdotq_s32(c10, va, vb0); c11 = vdotq_s32(c11, va, vb1);
        va = neon_pack_i16_to_s8_bias128(a2 + k, v128);
        c20 = vdotq_s32(c20, va, vb0); c21 = vdotq_s32(c21, va, vb1);
        va = neon_pack_i16_to_s8_bias128(a3 + k, v128);
        c30 = vdotq_s32(c30, va, vb0); c31 = vdotq_s32(c31, va, vb1);
        va = neon_pack_i16_to_s8_bias128(a4 + k, v128);
        c40 = vdotq_s32(c40, va, vb0); c41 = vdotq_s32(c41, va, vb1);
    }
    const int32_t bias[2] = {hsum_s32_neon(sb0) << 7, hsum_s32_neon(sb1) << 7};
    const int16_t* as[5] = {a0, a1, a2, a3, a4};
    const int8_t* bs[2] = {b0, b1};
    int32x4_t cs[5][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}, {c40, c41}};
    for (int r = 0; r < 5; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]) + bias[c];
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}
#endif // __ARM_FEATURE_DOTPROD || TLM_NEON_RUNTIME_DOTPROD

#if !defined(__ARM_FEATURE_DOTPROD)
#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline int32_t dot_i16_i8_1x1_neon(const int16_t* a, const int8_t* b, int K)
#else
inline int32_t dot_i16_i8_1x1(const int16_t* a, const int8_t* b, int K)
#endif
{
    int32x4_t c0 = vdupq_n_s32(0), c1 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t vb = vld1q_s8(b + k);
        int16x8_t vbl = vmovl_s8(vget_low_s8(vb));
        int16x8_t vbh = vmovl_s8(vget_high_s8(vb));
        int16x8_t val = vld1q_s16(a + k);
        int16x8_t vah = vld1q_s16(a + k + 8);
        c0 = vmlal_s16(c0, vget_low_s16(val), vget_low_s16(vbl));
        c1 = vmlal_s16(c1, vget_high_s16(val), vget_high_s16(vbl));
        c0 = vmlal_s16(c0, vget_low_s16(vah), vget_low_s16(vbh));
        c1 = vmlal_s16(c1, vget_high_s16(vah), vget_high_s16(vbh));
    }
    for (; k + 8 <= K; k += 8) {
        int16x8_t vb = vmovl_s8(vld1_s8(b + k));
        int16x8_t va = vld1q_s16(a + k);
        c0 = vmlal_s16(c0, vget_low_s16(va), vget_low_s16(vb));
        c1 = vmlal_s16(c1, vget_high_s16(va), vget_high_s16(vb));
    }
    int32_t s = hsum_s32_neon(vaddq_s32(c0, c1));
    for (; k < K; ++k) s += static_cast<int32_t>(a[k]) * static_cast<int32_t>(b[k]);
    return s;
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline void dot_i16_i8_1x4_neon(
#else
inline void dot_i16_i8_1x4(
#endif
    const int16_t* a,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[4])
{
    int32x4_t c0 = vdupq_n_s32(0), c1 = vdupq_n_s32(0);
    int32x4_t c2 = vdupq_n_s32(0), c3 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        int16x8_t va = vld1q_s16(a + k);
        int16x4_t val = vget_low_s16(va), vah = vget_high_s16(va);
        int16x8_t vb0 = vmovl_s8(vld1_s8(b0 + k));
        c0 = vmlal_s16(c0, val, vget_low_s16(vb0));
        c0 = vmlal_s16(c0, vah, vget_high_s16(vb0));
        int16x8_t vb1 = vmovl_s8(vld1_s8(b1 + k));
        c1 = vmlal_s16(c1, val, vget_low_s16(vb1));
        c1 = vmlal_s16(c1, vah, vget_high_s16(vb1));
        int16x8_t vb2 = vmovl_s8(vld1_s8(b2 + k));
        c2 = vmlal_s16(c2, val, vget_low_s16(vb2));
        c2 = vmlal_s16(c2, vah, vget_high_s16(vb2));
        int16x8_t vb3 = vmovl_s8(vld1_s8(b3 + k));
        c3 = vmlal_s16(c3, val, vget_low_s16(vb3));
        c3 = vmlal_s16(c3, vah, vget_high_s16(vb3));
    }
    int32_t s0 = hsum_s32_neon(c0), s1 = hsum_s32_neon(c1);
    int32_t s2 = hsum_s32_neon(c2), s3 = hsum_s32_neon(c3);
    for (; k < K; ++k) {
        int32_t ak = a[k];
        s0 += ak * b0[k]; s1 += ak * b1[k]; s2 += ak * b2[k]; s3 += ak * b3[k];
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline void dot_i16_i8_2x4_neon(
#else
inline void dot_i16_i8_2x4(
#endif
    const int16_t* a0, const int16_t* a1,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[2][4])
{
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0), c02 = vdupq_n_s32(0), c03 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0), c12 = vdupq_n_s32(0), c13 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        int16x8_t va0 = vld1q_s16(a0 + k);
        int16x8_t va1 = vld1q_s16(a1 + k);
        int16x4_t va0l = vget_low_s16(va0), va0h = vget_high_s16(va0);
        int16x4_t va1l = vget_low_s16(va1), va1h = vget_high_s16(va1);

        int16x8_t vb = vmovl_s8(vld1_s8(b0 + k));
        int16x4_t vbl = vget_low_s16(vb), vbh = vget_high_s16(vb);
        c00 = vmlal_s16(c00, va0l, vbl); c00 = vmlal_s16(c00, va0h, vbh);
        c10 = vmlal_s16(c10, va1l, vbl); c10 = vmlal_s16(c10, va1h, vbh);

        vb = vmovl_s8(vld1_s8(b1 + k));
        vbl = vget_low_s16(vb); vbh = vget_high_s16(vb);
        c01 = vmlal_s16(c01, va0l, vbl); c01 = vmlal_s16(c01, va0h, vbh);
        c11 = vmlal_s16(c11, va1l, vbl); c11 = vmlal_s16(c11, va1h, vbh);

        vb = vmovl_s8(vld1_s8(b2 + k));
        vbl = vget_low_s16(vb); vbh = vget_high_s16(vb);
        c02 = vmlal_s16(c02, va0l, vbl); c02 = vmlal_s16(c02, va0h, vbh);
        c12 = vmlal_s16(c12, va1l, vbl); c12 = vmlal_s16(c12, va1h, vbh);

        vb = vmovl_s8(vld1_s8(b3 + k));
        vbl = vget_low_s16(vb); vbh = vget_high_s16(vb);
        c03 = vmlal_s16(c03, va0l, vbl); c03 = vmlal_s16(c03, va0h, vbh);
        c13 = vmlal_s16(c13, va1l, vbl); c13 = vmlal_s16(c13, va1h, vbh);
    }
    const int16_t* as[2] = {a0, a1};
    const int8_t* bs[4] = {b0, b1, b2, b3};
    int32x4_t cs[2][4] = {{c00, c01, c02, c03}, {c10, c11, c12, c13}};
    for (int r = 0; r < 2; ++r)
        for (int c = 0; c < 4; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline void dot_i16_i8_3x2_neon(
#else
inline void dot_i16_i8_3x2(
#endif
    const int16_t* a0, const int16_t* a1, const int16_t* a2,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[3][2])
{
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        int16x8_t vb0 = vmovl_s8(vld1_s8(b0 + k));
        int16x8_t vb1 = vmovl_s8(vld1_s8(b1 + k));
        int16x4_t vb0l = vget_low_s16(vb0), vb0h = vget_high_s16(vb0);
        int16x4_t vb1l = vget_low_s16(vb1), vb1h = vget_high_s16(vb1);

        int16x8_t va = vld1q_s16(a0 + k);
        int16x4_t val = vget_low_s16(va), vah = vget_high_s16(va);
        c00 = vmlal_s16(c00, val, vb0l); c00 = vmlal_s16(c00, vah, vb0h);
        c01 = vmlal_s16(c01, val, vb1l); c01 = vmlal_s16(c01, vah, vb1h);

        va = vld1q_s16(a1 + k);
        val = vget_low_s16(va); vah = vget_high_s16(va);
        c10 = vmlal_s16(c10, val, vb0l); c10 = vmlal_s16(c10, vah, vb0h);
        c11 = vmlal_s16(c11, val, vb1l); c11 = vmlal_s16(c11, vah, vb1h);

        va = vld1q_s16(a2 + k);
        val = vget_low_s16(va); vah = vget_high_s16(va);
        c20 = vmlal_s16(c20, val, vb0l); c20 = vmlal_s16(c20, vah, vb0h);
        c21 = vmlal_s16(c21, val, vb1l); c21 = vmlal_s16(c21, vah, vb1h);
    }
    const int16_t* as[3] = {a0, a1, a2};
    const int8_t* bs[2] = {b0, b1};
    int32x4_t cs[3][2] = {{c00, c01}, {c10, c11}, {c20, c21}};
    for (int r = 0; r < 3; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline void dot_i16_i8_4x2_neon(
#else
inline void dot_i16_i8_4x2(
#endif
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[4][2])
{
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
    int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        int16x8_t vb0 = vmovl_s8(vld1_s8(b0 + k));
        int16x8_t vb1 = vmovl_s8(vld1_s8(b1 + k));
        int16x4_t vb0l = vget_low_s16(vb0), vb0h = vget_high_s16(vb0);
        int16x4_t vb1l = vget_low_s16(vb1), vb1h = vget_high_s16(vb1);

        int16x8_t va = vld1q_s16(a0 + k);
        int16x4_t val = vget_low_s16(va), vah = vget_high_s16(va);
        c00 = vmlal_s16(c00, val, vb0l); c00 = vmlal_s16(c00, vah, vb0h);
        c01 = vmlal_s16(c01, val, vb1l); c01 = vmlal_s16(c01, vah, vb1h);

        va = vld1q_s16(a1 + k);
        val = vget_low_s16(va); vah = vget_high_s16(va);
        c10 = vmlal_s16(c10, val, vb0l); c10 = vmlal_s16(c10, vah, vb0h);
        c11 = vmlal_s16(c11, val, vb1l); c11 = vmlal_s16(c11, vah, vb1h);

        va = vld1q_s16(a2 + k);
        val = vget_low_s16(va); vah = vget_high_s16(va);
        c20 = vmlal_s16(c20, val, vb0l); c20 = vmlal_s16(c20, vah, vb0h);
        c21 = vmlal_s16(c21, val, vb1l); c21 = vmlal_s16(c21, vah, vb1h);

        va = vld1q_s16(a3 + k);
        val = vget_low_s16(va); vah = vget_high_s16(va);
        c30 = vmlal_s16(c30, val, vb0l); c30 = vmlal_s16(c30, vah, vb0h);
        c31 = vmlal_s16(c31, val, vb1l); c31 = vmlal_s16(c31, vah, vb1h);
    }
    const int16_t* as[4] = {a0, a1, a2, a3};
    const int8_t* bs[2] = {b0, b1};
    int32x4_t cs[4][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}};
    for (int r = 0; r < 4; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline void dot_i16_i8_5x2_neon(
#else
inline void dot_i16_i8_5x2(
#endif
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3, const int16_t* a4,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[5][2])
{
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
    int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0);
    int32x4_t c40 = vdupq_n_s32(0), c41 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 8 <= K; k += 8) {
        int16x8_t vb0 = vmovl_s8(vld1_s8(b0 + k));
        int16x8_t vb1 = vmovl_s8(vld1_s8(b1 + k));
        int16x4_t vb0l = vget_low_s16(vb0), vb0h = vget_high_s16(vb0);
        int16x4_t vb1l = vget_low_s16(vb1), vb1h = vget_high_s16(vb1);

        int16x8_t va = vld1q_s16(a0 + k);
        int16x4_t val = vget_low_s16(va), vah = vget_high_s16(va);
        c00 = vmlal_s16(c00, val, vb0l); c00 = vmlal_s16(c00, vah, vb0h);
        c01 = vmlal_s16(c01, val, vb1l); c01 = vmlal_s16(c01, vah, vb1h);

        va = vld1q_s16(a1 + k);
        val = vget_low_s16(va); vah = vget_high_s16(va);
        c10 = vmlal_s16(c10, val, vb0l); c10 = vmlal_s16(c10, vah, vb0h);
        c11 = vmlal_s16(c11, val, vb1l); c11 = vmlal_s16(c11, vah, vb1h);

        va = vld1q_s16(a2 + k);
        val = vget_low_s16(va); vah = vget_high_s16(va);
        c20 = vmlal_s16(c20, val, vb0l); c20 = vmlal_s16(c20, vah, vb0h);
        c21 = vmlal_s16(c21, val, vb1l); c21 = vmlal_s16(c21, vah, vb1h);

        va = vld1q_s16(a3 + k);
        val = vget_low_s16(va); vah = vget_high_s16(va);
        c30 = vmlal_s16(c30, val, vb0l); c30 = vmlal_s16(c30, vah, vb0h);
        c31 = vmlal_s16(c31, val, vb1l); c31 = vmlal_s16(c31, vah, vb1h);

        va = vld1q_s16(a4 + k);
        val = vget_low_s16(va); vah = vget_high_s16(va);
        c40 = vmlal_s16(c40, val, vb0l); c40 = vmlal_s16(c40, vah, vb0h);
        c41 = vmlal_s16(c41, val, vb1l); c41 = vmlal_s16(c41, vah, vb1h);
    }
    const int16_t* as[5] = {a0, a1, a2, a3, a4};
    const int8_t* bs[2] = {b0, b1};
    int32x4_t cs[5][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}, {c40, c41}};
    for (int r = 0; r < 5; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}
#endif // !__ARM_FEATURE_DOTPROD

#if defined(TLM_NEON_RUNTIME_DOTPROD)
inline int32_t dot_i16_i8_1x1(const int16_t* a, const int8_t* b, int K) {
    return neon_has_dotprod() ? dot_i16_i8_1x1_dotprod(a, b, K)
                              : dot_i16_i8_1x1_neon(a, b, K);
}
inline void dot_i16_i8_1x4(
    const int16_t* a,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[4])
{
    if (neon_has_dotprod()) dot_i16_i8_1x4_dotprod(a, b0, b1, b2, b3, K, out);
    else dot_i16_i8_1x4_neon(a, b0, b1, b2, b3, K, out);
}
inline void dot_i16_i8_2x4(
    const int16_t* a0, const int16_t* a1,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[2][4])
{
    if (neon_has_dotprod()) dot_i16_i8_2x4_dotprod(a0, a1, b0, b1, b2, b3, K, out);
    else dot_i16_i8_2x4_neon(a0, a1, b0, b1, b2, b3, K, out);
}
inline void dot_i16_i8_3x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[3][2])
{
    if (neon_has_dotprod()) dot_i16_i8_3x2_dotprod(a0, a1, a2, b0, b1, K, out);
    else dot_i16_i8_3x2_neon(a0, a1, a2, b0, b1, K, out);
}
inline void dot_i16_i8_4x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[4][2])
{
    if (neon_has_dotprod()) dot_i16_i8_4x2_dotprod(a0, a1, a2, a3, b0, b1, K, out);
    else dot_i16_i8_4x2_neon(a0, a1, a2, a3, b0, b1, K, out);
}
inline void dot_i16_i8_5x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3, const int16_t* a4,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[5][2])
{
    if (neon_has_dotprod()) dot_i16_i8_5x2_dotprod(a0, a1, a2, a3, a4, b0, b1, K, out);
    else dot_i16_i8_5x2_neon(a0, a1, a2, a3, a4, b0, b1, K, out);
}
#endif // TLM_NEON_RUNTIME_DOTPROD

inline float dot_f32(const float* a, const float* b, int n) {
    float32x4_t acc0 = vdupq_n_f32(0.0f), acc1 = vdupq_n_f32(0.0f);
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        acc0 = neon_fma_f32(acc0, vld1q_f32(a + i), vld1q_f32(b + i));
        acc1 = neon_fma_f32(acc1, vld1q_f32(a + i + 4), vld1q_f32(b + i + 4));
    }
    acc0 = vaddq_f32(acc0, acc1);
    for (; i + 4 <= n; i += 4) {
        acc0 = neon_fma_f32(acc0, vld1q_f32(a + i), vld1q_f32(b + i));
    }
    float s = hsum_f32_neon(acc0);
    for (; i < n; ++i) s += a[i] * b[i];
    return s;
}

inline void dot_f32_1x4(
    const float* a,
    const float* b0, const float* b1, const float* b2, const float* b3,
    int K, float out[4])
{
    float32x4_t c0 = vdupq_n_f32(0.0f), c1 = vdupq_n_f32(0.0f);
    float32x4_t c2 = vdupq_n_f32(0.0f), c3 = vdupq_n_f32(0.0f);
    int k = 0;
    for (; k + 4 <= K; k += 4) {
        float32x4_t va = vld1q_f32(a + k);
        c0 = neon_fma_f32(c0, va, vld1q_f32(b0 + k));
        c1 = neon_fma_f32(c1, va, vld1q_f32(b1 + k));
        c2 = neon_fma_f32(c2, va, vld1q_f32(b2 + k));
        c3 = neon_fma_f32(c3, va, vld1q_f32(b3 + k));
    }
    float s0 = hsum_f32_neon(c0), s1 = hsum_f32_neon(c1);
    float s2 = hsum_f32_neon(c2), s3 = hsum_f32_neon(c3);
    for (; k < K; ++k) {
        float ak = a[k];
        s0 += ak * b0[k]; s1 += ak * b1[k]; s2 += ak * b2[k]; s3 += ak * b3[k];
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}

inline void dot_f32_2x4(
    const float* a0, const float* a1,
    const float* b0, const float* b1, const float* b2, const float* b3,
    int K, float out[2][4])
{
    float32x4_t c00 = vdupq_n_f32(0.0f), c01 = vdupq_n_f32(0.0f), c02 = vdupq_n_f32(0.0f), c03 = vdupq_n_f32(0.0f);
    float32x4_t c10 = vdupq_n_f32(0.0f), c11 = vdupq_n_f32(0.0f), c12 = vdupq_n_f32(0.0f), c13 = vdupq_n_f32(0.0f);
    int k = 0;
    for (; k + 4 <= K; k += 4) {
        float32x4_t va0 = vld1q_f32(a0 + k), va1 = vld1q_f32(a1 + k);
        float32x4_t vb0 = vld1q_f32(b0 + k);
        c00 = neon_fma_f32(c00, va0, vb0); c10 = neon_fma_f32(c10, va1, vb0);
        float32x4_t vb1 = vld1q_f32(b1 + k);
        c01 = neon_fma_f32(c01, va0, vb1); c11 = neon_fma_f32(c11, va1, vb1);
        float32x4_t vb2 = vld1q_f32(b2 + k);
        c02 = neon_fma_f32(c02, va0, vb2); c12 = neon_fma_f32(c12, va1, vb2);
        float32x4_t vb3 = vld1q_f32(b3 + k);
        c03 = neon_fma_f32(c03, va0, vb3); c13 = neon_fma_f32(c13, va1, vb3);
    }
    const float* as[2] = {a0, a1};
    const float* bs[4] = {b0, b1, b2, b3};
    float32x4_t cs[2][4] = {{c00, c01, c02, c03}, {c10, c11, c12, c13}};
    for (int r = 0; r < 2; ++r)
        for (int c = 0; c < 4; ++c) {
            float s = hsum_f32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += as[r][kk] * bs[c][kk];
            out[r][c] = s;
        }
}

#else
inline int32_t dot_i16_i8_1x1(const int16_t* a, const int8_t* b, int K) {
    int32_t s = 0;
    for (int k = 0; k < K; ++k) s += static_cast<int32_t>(a[k]) * static_cast<int32_t>(b[k]);
    return s;
}
inline void dot_i16_i8_1x4(
    const int16_t* a,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[4])
{
    int32_t s0 = 0, s1 = 0, s2 = 0, s3 = 0;
    for (int k = 0; k < K; ++k) {
        int32_t ak = a[k];
        s0 += ak * b0[k]; s1 += ak * b1[k]; s2 += ak * b2[k]; s3 += ak * b3[k];
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}
inline void dot_i16_i8_2x4(
    const int16_t* a0, const int16_t* a1,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[2][4])
{
    dot_i16_i8_1x4(a0, b0, b1, b2, b3, K, out[0]);
    dot_i16_i8_1x4(a1, b0, b1, b2, b3, K, out[1]);
}
inline void dot_i16_i8_4x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[4][2])
{
    const int16_t* as[4] = {a0, a1, a2, a3};
    for (int r = 0; r < 4; ++r) {
        out[r][0] = dot_i16_i8_1x1(as[r], b0, K);
        out[r][1] = dot_i16_i8_1x1(as[r], b1, K);
    }
}
inline void dot_i16_i8_3x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2,
    const int8_t* b0, const int8_t* b1, int K, int32_t out[3][2])
{
    const int16_t* as[3] = {a0, a1, a2};
    for (int r = 0; r < 3; ++r) { out[r][0] = dot_i16_i8_1x1(as[r], b0, K); out[r][1] = dot_i16_i8_1x1(as[r], b1, K); }
}
inline void dot_i16_i8_5x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3, const int16_t* a4,
    const int8_t* b0, const int8_t* b1, int K, int32_t out[5][2])
{
    const int16_t* as[5] = {a0, a1, a2, a3, a4};
    for (int r = 0; r < 5; ++r) { out[r][0] = dot_i16_i8_1x1(as[r], b0, K); out[r][1] = dot_i16_i8_1x1(as[r], b1, K); }
}
inline float dot_f32(const float* a, const float* b, int n) {
    float s = 0.0f;
    for (int i = 0; i < n; ++i) s += a[i] * b[i];
    return s;
}
inline void dot_f32_1x4(
    const float* a,
    const float* b0, const float* b1, const float* b2, const float* b3,
    int K, float out[4])
{
    out[0] = dot_f32(a, b0, K); out[1] = dot_f32(a, b1, K);
    out[2] = dot_f32(a, b2, K); out[3] = dot_f32(a, b3, K);
}
inline void dot_f32_2x4(
    const float* a0, const float* a1,
    const float* b0, const float* b1, const float* b2, const float* b3,
    int K, float out[2][4])
{
    dot_f32_1x4(a0, b0, b1, b2, b3, K, out[0]);
    dot_f32_1x4(a1, b0, b1, b2, b3, K, out[1]);
}
#endif

// Single-row matvec with pre-quantized input
inline void linear_mv_quant(const QuantVec& qx, const LinearI8& lin, float* y) {
    const int N = lin.N, K = lin.K;
    const int16_t* a = qx.q.data();
    const float sc = qx.scale * lin.scale;
    const int32_t zp = qx.zp;
    int n = 0;
    for (; n + 4 <= N; n += 4) {
        int32_t acc[4];
        dot_i16_i8_1x4(
            a,
            lin.w + static_cast<size_t>(n) * K,
            lin.w + static_cast<size_t>(n + 1) * K,
            lin.w + static_cast<size_t>(n + 2) * K,
            lin.w + static_cast<size_t>(n + 3) * K,
            K, acc);
        y[n]     = static_cast<float>(acc[0] - zp * lin.row_sum[n])     * sc + lin.bias[n];
        y[n + 1] = static_cast<float>(acc[1] - zp * lin.row_sum[n + 1]) * sc + lin.bias[n + 1];
        y[n + 2] = static_cast<float>(acc[2] - zp * lin.row_sum[n + 2]) * sc + lin.bias[n + 2];
        y[n + 3] = static_cast<float>(acc[3] - zp * lin.row_sum[n + 3]) * sc + lin.bias[n + 3];
    }
    for (; n < N; ++n) {
        int32_t acc = dot_i16_i8_1x1(a, lin.w + static_cast<size_t>(n) * K, K);
        y[n] = static_cast<float>(acc - zp * lin.row_sum[n]) * sc + lin.bias[n];
    }
}

// Batched matmul [M, K] x [N, K]^T using single-scale pre-quantized tensor [M * K]
inline void linear_mm_quant(const QuantVec& qx, int M, const LinearI8& lin, float* y) {
    const int N = lin.N, K = lin.K;
    const int16_t* base_a = qx.q.data();
    const float sc = qx.scale * lin.scale;
    const int32_t zp = qx.zp;

    int m = 0;
    for (; m + 4 <= M; m += 4) {
        const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
        const int16_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
        const int16_t* a2 = base_a + static_cast<size_t>(m + 2) * K;
        const int16_t* a3 = base_a + static_cast<size_t>(m + 3) * K;
        float* y0 = y + static_cast<size_t>(m) * N;
        float* y1 = y + static_cast<size_t>(m + 1) * N;
        float* y2 = y + static_cast<size_t>(m + 2) * N;
        float* y3 = y + static_cast<size_t>(m + 3) * N;
        int n = 0;
        for (; n + 2 <= N; n += 2) {
            int32_t acc[4][2];
            dot_i16_i8_4x2(a0, a1, a2, a3, lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K, K, acc);
            const int32_t z0 = zp * lin.row_sum[n], z1 = zp * lin.row_sum[n + 1];
            const float bi0 = lin.bias[n], bi1 = lin.bias[n + 1];
            y0[n] = static_cast<float>(acc[0][0] - z0) * sc + bi0; y0[n + 1] = static_cast<float>(acc[0][1] - z1) * sc + bi1;
            y1[n] = static_cast<float>(acc[1][0] - z0) * sc + bi0; y1[n + 1] = static_cast<float>(acc[1][1] - z1) * sc + bi1;
            y2[n] = static_cast<float>(acc[2][0] - z0) * sc + bi0; y2[n + 1] = static_cast<float>(acc[2][1] - z1) * sc + bi1;
            y3[n] = static_cast<float>(acc[3][0] - z0) * sc + bi0; y3[n + 1] = static_cast<float>(acc[3][1] - z1) * sc + bi1;
        }
        for (; n < N; ++n) {
            const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
            const int32_t zn = zp * lin.row_sum[n];
            const float bin = lin.bias[n];
            y0[n] = static_cast<float>(dot_i16_i8_1x1(a0, bn, K) - zn) * sc + bin;
            y1[n] = static_cast<float>(dot_i16_i8_1x1(a1, bn, K) - zn) * sc + bin;
            y2[n] = static_cast<float>(dot_i16_i8_1x1(a2, bn, K) - zn) * sc + bin;
            y3[n] = static_cast<float>(dot_i16_i8_1x1(a3, bn, K) - zn) * sc + bin;
        }
    }
    if (m + 2 <= M) {
        const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
        const int16_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
        float* y0 = y + static_cast<size_t>(m) * N;
        float* y1 = y + static_cast<size_t>(m + 1) * N;
        int n = 0;
        for (; n + 4 <= N; n += 4) {
            int32_t acc[2][4];
            dot_i16_i8_2x4(a0, a1,
                lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K,
                lin.w + static_cast<size_t>(n + 2) * K, lin.w + static_cast<size_t>(n + 3) * K, K, acc);
            for (int c = 0; c < 4; ++c) {
                const int32_t zc = zp * lin.row_sum[n + c];
                const float bic = lin.bias[n + c];
                y0[n + c] = static_cast<float>(acc[0][c] - zc) * sc + bic;
                y1[n + c] = static_cast<float>(acc[1][c] - zc) * sc + bic;
            }
        }
        for (; n < N; ++n) {
            const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
            const int32_t zn = zp * lin.row_sum[n];
            y0[n] = static_cast<float>(dot_i16_i8_1x1(a0, bn, K) - zn) * sc + lin.bias[n];
            y1[n] = static_cast<float>(dot_i16_i8_1x1(a1, bn, K) - zn) * sc + lin.bias[n];
        }
        m += 2;
    }
    if (m < M) {
        const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
        float* y0 = y + static_cast<size_t>(m) * N;
        int n = 0;
        for (; n + 4 <= N; n += 4) {
            int32_t acc[4];
            dot_i16_i8_1x4(a0,
                lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K,
                lin.w + static_cast<size_t>(n + 2) * K, lin.w + static_cast<size_t>(n + 3) * K, K, acc);
            for (int c = 0; c < 4; ++c) {
                y0[n + c] = static_cast<float>(acc[c] - zp * lin.row_sum[n + c]) * sc + lin.bias[n + c];
            }
        }
        for (; n < N; ++n) {
            y0[n] = static_cast<float>(dot_i16_i8_1x1(a0, lin.w + static_cast<size_t>(n) * K, K) - zp * lin.row_sum[n]) * sc + lin.bias[n];
        }
    }
}

// Batched matmul [M, K] x [N, K]^T with PER-ROW dynamic quantization (exact single-token parity!)
inline void linear_mm_quant_rows(const QuantRows& qr, const LinearI8& lin, float* y) {
    const int M = qr.M, N = lin.N, K = lin.K;
    const int16_t* base_a = qr.q.data();
    const float lsc = lin.scale;

    int m = 0;
    while (m < M) {
        const int rem = M - m;
        if (rem >= 4) {
            const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
            const int16_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
            const int16_t* a2 = base_a + static_cast<size_t>(m + 2) * K;
            const int16_t* a3 = base_a + static_cast<size_t>(m + 3) * K;
            const float sc0 = qr.scale[m] * lsc, sc1 = qr.scale[m + 1] * lsc, sc2 = qr.scale[m + 2] * lsc, sc3 = qr.scale[m + 3] * lsc;
            const int32_t zp0 = qr.zp[m], zp1 = qr.zp[m + 1], zp2 = qr.zp[m + 2], zp3 = qr.zp[m + 3];
            float* y0 = y + static_cast<size_t>(m) * N;
            float* y1 = y + static_cast<size_t>(m + 1) * N;
            float* y2 = y + static_cast<size_t>(m + 2) * N;
            float* y3 = y + static_cast<size_t>(m + 3) * N;
            int n = 0;
            for (; n + 2 <= N; n += 2) {
                int32_t acc[4][2];
                dot_i16_i8_4x2(a0, a1, a2, a3, lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K, K, acc);
                const int32_t rs0 = lin.row_sum[n], rs1 = lin.row_sum[n + 1];
                const float bi0 = lin.bias[n], bi1 = lin.bias[n + 1];
                y0[n] = static_cast<float>(acc[0][0] - zp0 * rs0) * sc0 + bi0; y0[n + 1] = static_cast<float>(acc[0][1] - zp0 * rs1) * sc0 + bi1;
                y1[n] = static_cast<float>(acc[1][0] - zp1 * rs0) * sc1 + bi0; y1[n + 1] = static_cast<float>(acc[1][1] - zp1 * rs1) * sc1 + bi1;
                y2[n] = static_cast<float>(acc[2][0] - zp2 * rs0) * sc2 + bi0; y2[n + 1] = static_cast<float>(acc[2][1] - zp2 * rs1) * sc2 + bi1;
                y3[n] = static_cast<float>(acc[3][0] - zp3 * rs0) * sc3 + bi0; y3[n + 1] = static_cast<float>(acc[3][1] - zp3 * rs1) * sc3 + bi1;
            }
            for (; n < N; ++n) {
                const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                const int32_t rsn = lin.row_sum[n];
                const float bin = lin.bias[n];
                y0[n] = static_cast<float>(dot_i16_i8_1x1(a0, bn, K) - zp0 * rsn) * sc0 + bin;
                y1[n] = static_cast<float>(dot_i16_i8_1x1(a1, bn, K) - zp1 * rsn) * sc1 + bin;
                y2[n] = static_cast<float>(dot_i16_i8_1x1(a2, bn, K) - zp2 * rsn) * sc2 + bin;
                y3[n] = static_cast<float>(dot_i16_i8_1x1(a3, bn, K) - zp3 * rsn) * sc3 + bin;
            }
            m += 4;
        } else if (rem == 3) {
            const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
            const int16_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
            const int16_t* a2 = base_a + static_cast<size_t>(m + 2) * K;
            const float sc0 = qr.scale[m] * lsc, sc1 = qr.scale[m + 1] * lsc, sc2 = qr.scale[m + 2] * lsc;
            const int32_t zp0 = qr.zp[m], zp1 = qr.zp[m + 1], zp2 = qr.zp[m + 2];
            float* y0 = y + static_cast<size_t>(m) * N;
            float* y1 = y + static_cast<size_t>(m + 1) * N;
            float* y2 = y + static_cast<size_t>(m + 2) * N;
            int n = 0;
            for (; n + 2 <= N; n += 2) {
                int32_t acc[3][2];
                dot_i16_i8_3x2(a0, a1, a2, lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K, K, acc);
                const int32_t rs0 = lin.row_sum[n], rs1 = lin.row_sum[n + 1];
                const float bi0 = lin.bias[n], bi1 = lin.bias[n + 1];
                y0[n] = static_cast<float>(acc[0][0] - zp0 * rs0) * sc0 + bi0; y0[n + 1] = static_cast<float>(acc[0][1] - zp0 * rs1) * sc0 + bi1;
                y1[n] = static_cast<float>(acc[1][0] - zp1 * rs0) * sc1 + bi0; y1[n + 1] = static_cast<float>(acc[1][1] - zp1 * rs1) * sc1 + bi1;
                y2[n] = static_cast<float>(acc[2][0] - zp2 * rs0) * sc2 + bi0; y2[n + 1] = static_cast<float>(acc[2][1] - zp2 * rs1) * sc2 + bi1;
            }
            for (; n < N; ++n) {
                const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                const int32_t rsn = lin.row_sum[n];
                const float bin = lin.bias[n];
                y0[n] = static_cast<float>(dot_i16_i8_1x1(a0, bn, K) - zp0 * rsn) * sc0 + bin;
                y1[n] = static_cast<float>(dot_i16_i8_1x1(a1, bn, K) - zp1 * rsn) * sc1 + bin;
                y2[n] = static_cast<float>(dot_i16_i8_1x1(a2, bn, K) - zp2 * rsn) * sc2 + bin;
            }
            m += 3;
        } else if (rem == 2) {
            const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
            const int16_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
            const float sc0 = qr.scale[m] * lsc, sc1 = qr.scale[m + 1] * lsc;
            const int32_t zp0 = qr.zp[m], zp1 = qr.zp[m + 1];
            float* y0 = y + static_cast<size_t>(m) * N;
            float* y1 = y + static_cast<size_t>(m + 1) * N;
            int n = 0;
            for (; n + 4 <= N; n += 4) {
                int32_t acc[2][4];
                dot_i16_i8_2x4(a0, a1,
                    lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K,
                    lin.w + static_cast<size_t>(n + 2) * K, lin.w + static_cast<size_t>(n + 3) * K, K, acc);
                for (int c = 0; c < 4; ++c) {
                    const int32_t rsc = lin.row_sum[n + c];
                    const float bic = lin.bias[n + c];
                    y0[n + c] = static_cast<float>(acc[0][c] - zp0 * rsc) * sc0 + bic;
                    y1[n + c] = static_cast<float>(acc[1][c] - zp1 * rsc) * sc1 + bic;
                }
            }
            for (; n < N; ++n) {
                const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                const int32_t rsn = lin.row_sum[n];
                y0[n] = static_cast<float>(dot_i16_i8_1x1(a0, bn, K) - zp0 * rsn) * sc0 + lin.bias[n];
                y1[n] = static_cast<float>(dot_i16_i8_1x1(a1, bn, K) - zp1 * rsn) * sc1 + lin.bias[n];
            }
            m += 2;
        } else {
            const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
            const float sc0 = qr.scale[m] * lsc;
            const int32_t zp0 = qr.zp[m];
            float* y0 = y + static_cast<size_t>(m) * N;
            int n = 0;
            for (; n + 4 <= N; n += 4) {
                int32_t acc[4];
                dot_i16_i8_1x4(a0,
                    lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K,
                    lin.w + static_cast<size_t>(n + 2) * K, lin.w + static_cast<size_t>(n + 3) * K, K, acc);
                for (int c = 0; c < 4; ++c) {
                    y0[n + c] = static_cast<float>(acc[c] - zp0 * lin.row_sum[n + c]) * sc0 + lin.bias[n + c];
                }
            }
            for (; n < N; ++n) {
                y0[n] = static_cast<float>(dot_i16_i8_1x1(a0, lin.w + static_cast<size_t>(n) * K, K) - zp0 * lin.row_sum[n]) * sc0 + lin.bias[n];
            }
            m += 1;
        }
    }
}

inline void linear_mv_f32(const float* x, const LinearI8& lin, float* y) {
    const int N = lin.N, K = lin.K;
    int n = 0;
    for (; n + 4 <= N; n += 4) {
        float acc[4];
        dot_f32_1x4(
            x,
            lin.wf + static_cast<size_t>(n) * K,
            lin.wf + static_cast<size_t>(n + 1) * K,
            lin.wf + static_cast<size_t>(n + 2) * K,
            lin.wf + static_cast<size_t>(n + 3) * K,
            K, acc);
        y[n]     = acc[0] + lin.bias[n];
        y[n + 1] = acc[1] + lin.bias[n + 1];
        y[n + 2] = acc[2] + lin.bias[n + 2];
        y[n + 3] = acc[3] + lin.bias[n + 3];
    }
    for (; n < N; ++n) {
        y[n] = dot_f32(x, lin.wf + static_cast<size_t>(n) * K, K) + lin.bias[n];
    }
}

inline void linear_mm_f32(const float* x, int M, const LinearI8& lin, float* y) {
    const int N = lin.N, K = lin.K;
    int n = 0;
    for (; n + 4 <= N; n += 4) {
        const float* b0 = lin.wf + static_cast<size_t>(n) * K;
        const float* b1 = lin.wf + static_cast<size_t>(n + 1) * K;
        const float* b2 = lin.wf + static_cast<size_t>(n + 2) * K;
        const float* b3 = lin.wf + static_cast<size_t>(n + 3) * K;
        const float bi0 = lin.bias[n], bi1 = lin.bias[n + 1];
        const float bi2 = lin.bias[n + 2], bi3 = lin.bias[n + 3];
        int m = 0;
        for (; m + 2 <= M; m += 2) {
            float acc[2][4];
            dot_f32_2x4(x + static_cast<size_t>(m) * K, x + static_cast<size_t>(m + 1) * K, b0, b1, b2, b3, K, acc);
            float* y0 = y + static_cast<size_t>(m) * N;
            float* y1 = y + static_cast<size_t>(m + 1) * N;
            y0[n] = acc[0][0] + bi0; y0[n + 1] = acc[0][1] + bi1; y0[n + 2] = acc[0][2] + bi2; y0[n + 3] = acc[0][3] + bi3;
            y1[n] = acc[1][0] + bi0; y1[n + 1] = acc[1][1] + bi1; y1[n + 2] = acc[1][2] + bi2; y1[n + 3] = acc[1][3] + bi3;
        }
        if (m < M) {
            float acc[4];
            dot_f32_1x4(x + static_cast<size_t>(m) * K, b0, b1, b2, b3, K, acc);
            float* ym = y + static_cast<size_t>(m) * N;
            ym[n] = acc[0] + bi0; ym[n + 1] = acc[1] + bi1; ym[n + 2] = acc[2] + bi2; ym[n + 3] = acc[3] + bi3;
        }
    }
    for (; n < N; ++n) {
        const float* bn = lin.wf + static_cast<size_t>(n) * K;
        const float bin = lin.bias[n];
        for (int m = 0; m < M; ++m) {
            y[static_cast<size_t>(m) * N + n] = dot_f32(x + static_cast<size_t>(m) * K, bn, K) + bin;
        }
    }
}

struct GeluLut {
    static constexpr float RANGE = 8.0f;
    static constexpr float RES = 512.0f;
    static constexpr int SIZE = 8194; // 32 KB, L1-resident, < 2e-7 max interpolation error
    float tbl[SIZE];
    GeluLut() {
        constexpr float inv_sqrt2 = 0.7071067811865475f;
        for (int i = 0; i < SIZE; ++i) {
            float x = static_cast<float>(i) / RES - RANGE;
            tbl[i] = 0.5f * x * (1.0f + std::erff(x * inv_sqrt2));
        }
    }
};

inline void gelu_inplace(float* a, int n) {
    static const GeluLut lut;
    for (int i = 0; i < n; ++i) {
        float x = a[i];
        if (x >= GeluLut::RANGE) continue;
        if (x <= -GeluLut::RANGE) { a[i] = 0.0f; continue; }
        float p = (x + GeluLut::RANGE) * GeluLut::RES;
        int idx = static_cast<int>(p);
        float frac = p - static_cast<float>(idx);
        a[i] = lut.tbl[idx] + (lut.tbl[idx + 1] - lut.tbl[idx]) * frac;
    }
}

inline void log_softmax_inplace(float* lp, int n) {
    float mx = lp[0];
    for (int i = 1; i < n; ++i) if (lp[i] > mx) mx = lp[i];
    float z = 0.0f;
    for (int i = 0; i < n; ++i) z += std::exp(lp[i] - mx);
    const float lz = mx + std::log(z);
    for (int i = 0; i < n; ++i) lp[i] -= lz;
}

// Single-query multi-head attention over `len` keys/values [len, D] with optional key mask
inline void attend_single(
    const float* q, const float* k, const float* v, int len,
    const float* key_bias, // nullptr or float[len]
    int heads, int D, float* out, float* sc)
{
    const int dk = D / heads;
    const float scale = 1.0f / std::sqrt(static_cast<float>(dk));
    for (int h = 0; h < heads; ++h) {
        const int ho = h * dk;
        const float* qh = q + ho;
        float mx = -std::numeric_limits<float>::infinity();
        for (int j = 0; j < len; ++j) {
            float s = dot_f32(qh, k + static_cast<size_t>(j) * D + ho, dk) * scale;
            if (key_bias) s += key_bias[j];
            sc[j] = s;
            if (s > mx) mx = s;
        }
        float z = 0.0f;
        for (int j = 0; j < len; ++j) {
            float e = std::exp(sc[j] - mx);
            sc[j] = e;
            z += e;
        }
        const float inv = 1.0f / z;
        float* oh = out + ho;
        std::memset(oh, 0, static_cast<size_t>(dk) * sizeof(float));
        for (int j = 0; j < len; ++j) {
            const float p = sc[j] * inv;
            const float* vh = v + static_cast<size_t>(j) * D + ho;
#if defined(TLM_USE_WASM_SIMD)
            const v128_t vp = wasm_f32x4_splat(p);
            int i = 0;
            for (; i + 8 <= dk; i += 8) {
                wasm_v128_store(oh + i, wasm_f32x4_add(wasm_v128_load(oh + i), wasm_f32x4_mul(vp, wasm_v128_load(vh + i))));
                wasm_v128_store(oh + i + 4, wasm_f32x4_add(wasm_v128_load(oh + i + 4), wasm_f32x4_mul(vp, wasm_v128_load(vh + i + 4))));
            }
            for (; i + 4 <= dk; i += 4) {
                wasm_v128_store(oh + i, wasm_f32x4_add(wasm_v128_load(oh + i), wasm_f32x4_mul(vp, wasm_v128_load(vh + i))));
            }
            for (; i < dk; ++i) oh[i] += p * vh[i];
#elif defined(TLM_USE_AVX2) || defined(TLM_USE_AVX512)
            const __m256 vp = _mm256_set1_ps(p);
            int i = 0;
            for (; i + 8 <= dk; i += 8) {
                _mm256_storeu_ps(oh + i, _mm256_fmadd_ps(vp, _mm256_loadu_ps(vh + i), _mm256_loadu_ps(oh + i)));
            }
            for (; i < dk; ++i) oh[i] += p * vh[i];
#elif defined(TLM_USE_NEON)
            const float32x4_t vp = vdupq_n_f32(p);
            int i = 0;
            for (; i + 8 <= dk; i += 8) {
                vst1q_f32(oh + i, neon_fma_f32(vld1q_f32(oh + i), vp, vld1q_f32(vh + i)));
                vst1q_f32(oh + i + 4, neon_fma_f32(vld1q_f32(oh + i + 4), vp, vld1q_f32(vh + i + 4)));
            }
            for (; i + 4 <= dk; i += 4) {
                vst1q_f32(oh + i, neon_fma_f32(vld1q_f32(oh + i), vp, vld1q_f32(vh + i)));
            }
            for (; i < dk; ++i) oh[i] += p * vh[i];
#else
            for (int i = 0; i < dk; ++i) oh[i] += p * vh[i];
#endif
        }
    }
}

// ============================================================================
// Seq2Seq Model
// ============================================================================
struct EncLayer {
    LayerNorm n1, n2;
    LinearI8 q, k, v, o, fa, fb;
};

struct DecLayer {
    LayerNorm n1, n2, n3;
    LinearI8 sq, sk, sv, so;
    LinearI8 cq, ck, cv, co;
    LinearI8 fa, fb;
};

struct EncState {
    std::vector<int32_t> src_ids;
    std::vector<float> pad_bias; // [S] (0.0 or -1e4)
    std::vector<float> mem;      // [S * D]
    std::vector<std::vector<float>> ck; // [n_dec][S * D]
    std::vector<std::vector<float>> cv; // [n_dec][S * D]
};

struct DecState {
    std::vector<std::vector<float>> k; // [n_dec][max_tgt_pos * D]
    std::vector<std::vector<float>> v; // [n_dec][max_tgt_pos * D]

    void init(int n_dec, int max_pos, int D) {
        const size_t sz = static_cast<size_t>(max_pos) * D;
        if (static_cast<int>(k.size()) != n_dec) {
            k.assign(n_dec, std::vector<float>(sz, 0.0f));
            v.assign(n_dec, std::vector<float>(sz, 0.0f));
        } else {
            for (int l = 0; l < n_dec; ++l) {
                if (k[l].size() < sz) k[l].resize(sz, 0.0f);
                if (v[l].size() < sz) v[l].resize(sz, 0.0f);
            }
        }
    }

    void copy_prefix_from(const DecState& src, size_t n_floats) {
        for (size_t l = 0; l < k.size(); ++l) {
            std::memcpy(k[l].data(), src.k[l].data(), n_floats * sizeof(float));
            std::memcpy(v[l].data(), src.v[l].data(), n_floats * sizeof(float));
        }
    }
};

struct EncScratch {
    std::vector<float> x, y, q, k, v, a, tmp, ff, sc;
    QuantVec qv;

    void ensure(int S, int D, int ff_dim) {
        const size_t sd = static_cast<size_t>(S) * D;
        const size_t sf = static_cast<size_t>(S) * ff_dim;
        if (x.size() < sd) {
            x.resize(sd); y.resize(sd); q.resize(sd); k.resize(sd);
            v.resize(sd); a.resize(sd); tmp.resize(sd);
        }
        if (ff.size() < sf) ff.resize(sf);
        if (static_cast<int>(sc.size()) < std::max(S, 1)) sc.resize(std::max(S, 1));
    }
};

struct Seq2SeqScratch {
    std::vector<float> x, y, q, a, tmp, ff, sc;
    QuantVec qv;

    void ensure(int D, int ff_dim, int max_len) {
        if (static_cast<int>(x.size()) < D) {
            x.resize(D); y.resize(D); q.resize(D); a.resize(D); tmp.resize(D);
        }
        if (static_cast<int>(ff.size()) < ff_dim) ff.resize(ff_dim);
        if (static_cast<int>(sc.size()) < max_len) sc.resize(max_len);
    }
};

struct BatchDecScratch {
    std::vector<float> x, y, q, k, v, a, tmp, ff, sc, lp;
    QuantRows qr;

    void ensure(int B, int D, int ff_dim, int V, int max_len) {
        const size_t bd = static_cast<size_t>(B) * D;
        const size_t bf = static_cast<size_t>(B) * ff_dim;
        const size_t bv = static_cast<size_t>(B) * V;
        if (x.size() < bd) {
            x.resize(bd); y.resize(bd); q.resize(bd); k.resize(bd);
            v.resize(bd); a.resize(bd); tmp.resize(bd);
        }
        if (ff.size() < bf) ff.resize(bf);
        if (lp.size() < bv) lp.resize(bv);
        if (static_cast<int>(sc.size()) < max_len) sc.resize(max_len);
    }
};

struct BeamScratch {
    std::vector<DecState> cur, nxt;
    std::vector<std::vector<int32_t>> ys, nys;
    std::vector<float> sc, nsc;
    std::vector<uint8_t> fin, nfin;
    std::vector<int> active;
    std::vector<int32_t> active_toks;

    void ensure(int K, int n_dec, int max_pos, int D) {
        if (static_cast<int>(cur.size()) < K) {
            cur.resize(K);
            nxt.resize(K);
            ys.resize(K);
            nys.resize(K);
            sc.resize(K);
            nsc.resize(K);
            fin.resize(K);
            nfin.resize(K);
        }
        for (int b = 0; b < K; ++b) {
            cur[b].init(n_dec, max_pos, D);
            nxt[b].init(n_dec, max_pos, D);
        }
        active.reserve(K);
        active_toks.reserve(K);
    }
};

struct BeamResult {
    std::vector<int32_t> ids; // without BOS/EOS
    float score = -1e9f;
};

struct Seq2SeqModel {
    GGUFFile gguf;
    int D = 0, heads = 0, n_enc = 0, n_dec = 0, ff_dim = 0;
    int n_src = 0, n_tgt = 0, max_src_pos = 0, max_tgt_pos = 0;
    const float* se = nullptr;
    const float* sp = nullptr;
    const float* te = nullptr;
    const float* tp = nullptr;
    LayerNorm ne, nd;
    LinearI8 out;
    std::vector<EncLayer> enc;
    std::vector<DecLayer> dec;
    mutable EncScratch enc_scratch;
    mutable Seq2SeqScratch score_scratch;
    mutable BatchDecScratch batch_scratch;
    mutable DecState score_dec;
    mutable std::vector<float> score_lp; // flat [max_tgt_pos * n_tgt]
    mutable BeamScratch beam_scratch;

    bool load_from_buffer(const uint8_t* buf, size_t len, std::string& err) {
        if (!gguf.parse_copy(buf, len, err)) return false;
        return init_from_gguf(err);
    }

    bool load_from_vec(std::vector<uint8_t>&& buf, std::string& err) {
        if (!gguf.parse_move(std::move(buf), err)) return false;
        return init_from_gguf(err);
    }

    EncState encode(const int32_t* src_ids, int S, CancelToken cancel = {}, bool* out_cancelled = nullptr) const {
        if (out_cancelled) *out_cancelled = false;
        if (cancel.cancelled()) {
            if (out_cancelled) *out_cancelled = true;
            return {};
        }
        EncState st;
        st.src_ids.assign(src_ids, src_ids + S);
        st.pad_bias.resize(S);
        for (int i = 0; i < S; ++i) st.pad_bias[i] = (src_ids[i] == 0) ? -1e4f : 0.0f;

        enc_scratch.ensure(S, D, ff_dim);
        auto& x = enc_scratch.x;
        auto& y = enc_scratch.y;
        auto& q = enc_scratch.q;
        auto& k = enc_scratch.k;
        auto& v = enc_scratch.v;
        auto& a = enc_scratch.a;
        auto& tmp = enc_scratch.tmp;
        auto& ff = enc_scratch.ff;
        auto& sc = enc_scratch.sc;
        auto& qv = enc_scratch.qv;

        const float sqrt_d = std::sqrt(static_cast<float>(D));
        for (int i = 0; i < S; ++i) {
            int sid = src_ids[i];
            if (sid < 0 || sid >= n_src) sid = 0;
            const float* ew = se + static_cast<size_t>(sid) * D;
            const float* pw = sp + static_cast<size_t>(std::min(i, max_src_pos - 1)) * D;
            float* dst = x.data() + static_cast<size_t>(i) * D;
            for (int j = 0; j < D; ++j) dst[j] = ew[j] * sqrt_d + pw[j];
        }

        for (const auto& l : enc) {
            if (cancel.cancelled()) {
                if (out_cancelled) *out_cancelled = true;
                return {};
            }
            for (int i = 0; i < S; ++i) l.n1.apply(x.data() + static_cast<size_t>(i) * D, y.data() + static_cast<size_t>(i) * D);
            qv.quantize(y.data(), S * D);
            linear_mm_quant(qv, S, l.q, q.data());
            linear_mm_quant(qv, S, l.k, k.data());
            linear_mm_quant(qv, S, l.v, v.data());

            for (int i = 0; i < S; ++i) {
                attend_single(q.data() + static_cast<size_t>(i) * D, k.data(), v.data(), S, st.pad_bias.data(), heads, D, a.data() + static_cast<size_t>(i) * D, sc.data());
            }
            qv.quantize(a.data(), S * D);
            linear_mm_quant(qv, S, l.o, tmp.data());
            add_inplace(x.data(), tmp.data(), S * D);

            for (int i = 0; i < S; ++i) l.n2.apply(x.data() + static_cast<size_t>(i) * D, y.data() + static_cast<size_t>(i) * D);
            qv.quantize(y.data(), S * D);
            linear_mm_quant(qv, S, l.fa, ff.data());
            gelu_inplace(ff.data(), S * ff_dim);
            qv.quantize(ff.data(), S * ff_dim);
            linear_mm_quant(qv, S, l.fb, tmp.data());
            add_inplace(x.data(), tmp.data(), S * D);
        }

        if (cancel.cancelled()) {
            if (out_cancelled) *out_cancelled = true;
            return {};
        }

        st.mem.resize(static_cast<size_t>(S) * D);
        for (int i = 0; i < S; ++i) ne.apply(x.data() + static_cast<size_t>(i) * D, st.mem.data() + static_cast<size_t>(i) * D);

        // Precompute cross-attention K/V for all decoder layers
        st.ck.resize(n_dec);
        st.cv.resize(n_dec);
        qv.quantize(st.mem.data(), S * D);
        for (int li = 0; li < n_dec; ++li) {
            if (cancel.cancelled()) {
                if (out_cancelled) *out_cancelled = true;
                return {};
            }
            st.ck[li].resize(static_cast<size_t>(S) * D);
            st.cv[li].resize(static_cast<size_t>(S) * D);
            linear_mm_quant(qv, S, dec[li].ck, st.ck[li].data());
            linear_mm_quant(qv, S, dec[li].cv, st.cv[li].data());
        }
        return st;
    }

    // Single-token KV-cached decoder step
    bool step(const EncState& e, DecState& st, int32_t token, int pos, Seq2SeqScratch& r, float* logp_out, CancelToken cancel = {}) const {
        const int S = static_cast<int>(e.src_ids.size());
        r.ensure(D, ff_dim, std::max(S, pos + 1));
        const float sqrt_d = std::sqrt(static_cast<float>(D));
        int tid = (token >= 0 && token < n_tgt) ? token : 0;
        const float* tw = te + static_cast<size_t>(tid) * D;
        const float* pw = tp + static_cast<size_t>(std::min(pos, max_tgt_pos - 1)) * D;
        for (int j = 0; j < D; ++j) r.x[j] = tw[j] * sqrt_d + pw[j];

        for (int li = 0; li < n_dec; ++li) {
            if (cancel.cancelled()) return false;
            const auto& l = dec[li];
            l.n1.apply(r.x.data(), r.y.data());
            r.qv.quantize(r.y.data(), D);
            linear_mv_quant(r.qv, l.sq, r.q.data());
            linear_mv_quant(r.qv, l.sk, st.k[li].data() + static_cast<size_t>(pos) * D);
            linear_mv_quant(r.qv, l.sv, st.v[li].data() + static_cast<size_t>(pos) * D);
            attend_single(r.q.data(), st.k[li].data(), st.v[li].data(), pos + 1, nullptr, heads, D, r.a.data(), r.sc.data());
            r.qv.quantize(r.a.data(), D);
            linear_mv_quant(r.qv, l.so, r.tmp.data());
            add_inplace(r.x.data(), r.tmp.data(), D);

            l.n2.apply(r.x.data(), r.y.data());
            r.qv.quantize(r.y.data(), D);
            linear_mv_quant(r.qv, l.cq, r.q.data());
            attend_single(r.q.data(), e.ck[li].data(), e.cv[li].data(), S, e.pad_bias.data(), heads, D, r.a.data(), r.sc.data());
            r.qv.quantize(r.a.data(), D);
            linear_mv_quant(r.qv, l.co, r.tmp.data());
            add_inplace(r.x.data(), r.tmp.data(), D);

            l.n3.apply(r.x.data(), r.y.data());
            r.qv.quantize(r.y.data(), D);
            linear_mv_quant(r.qv, l.fa, r.ff.data());
            gelu_inplace(r.ff.data(), ff_dim);
            r.qv.quantize(r.ff.data(), ff_dim);
            linear_mv_quant(r.qv, l.fb, r.tmp.data());
            add_inplace(r.x.data(), r.tmp.data(), D);
        }

        nd.apply(r.x.data(), r.y.data());
        if (out.is_f32) {
            linear_mv_f32(r.y.data(), out, logp_out);
        } else {
            r.qv.quantize(r.y.data(), D);
            linear_mv_quant(r.qv, out, logp_out);
        }
        log_softmax_inplace(logp_out, n_tgt);
        return true;
    }

    // Layer-by-layer causal batched decoder for `L` consecutive positions [start_pos .. start_pos + L - 1].
    // Uses per-row dynamic quantization -> 100% bit-identical to calling step() L times,
    // while running all linear layers as 2x4 batched GEMMs.
    bool step_causal_batch(
        const EncState& e, DecState& st,
        const int32_t* tokens, int start_pos, int L,
        float* logp_out, CancelToken cancel = {}) const
    {
        if (L <= 0) return true;
        if (L == 1) {
            return step(e, st, tokens[0], start_pos, score_scratch, logp_out, cancel);
        }
        const int S = static_cast<int>(e.src_ids.size());
        auto& b = batch_scratch;
        b.ensure(L, D, ff_dim, n_tgt, std::max(S, start_pos + L));

        const float sqrt_d = std::sqrt(static_cast<float>(D));
        for (int p = 0; p < L; ++p) {
            int tid = (tokens[p] >= 0 && tokens[p] < n_tgt) ? tokens[p] : 0;
            const float* tw = te + static_cast<size_t>(tid) * D;
            const float* pw = tp + static_cast<size_t>(std::min(start_pos + p, max_tgt_pos - 1)) * D;
            float* dst = b.x.data() + static_cast<size_t>(p) * D;
            for (int j = 0; j < D; ++j) dst[j] = tw[j] * sqrt_d + pw[j];
        }

        for (int li = 0; li < n_dec; ++li) {
            if (cancel.cancelled()) return false;
            const auto& l = dec[li];
            for (int p = 0; p < L; ++p) l.n1.apply(b.x.data() + static_cast<size_t>(p) * D, b.y.data() + static_cast<size_t>(p) * D);
            b.qr.quantize_rows(b.y.data(), L, D);
            linear_mm_quant_rows(b.qr, l.sq, b.q.data());
            linear_mm_quant_rows(b.qr, l.sk, st.k[li].data() + static_cast<size_t>(start_pos) * D);
            linear_mm_quant_rows(b.qr, l.sv, st.v[li].data() + static_cast<size_t>(start_pos) * D);
            for (int p = 0; p < L; ++p) {
                attend_single(
                    b.q.data() + static_cast<size_t>(p) * D,
                    st.k[li].data(), st.v[li].data(), start_pos + p + 1,
                    nullptr, heads, D,
                    b.a.data() + static_cast<size_t>(p) * D, b.sc.data());
            }
            b.qr.quantize_rows(b.a.data(), L, D);
            linear_mm_quant_rows(b.qr, l.so, b.tmp.data());
            add_inplace(b.x.data(), b.tmp.data(), L * D);

            for (int p = 0; p < L; ++p) l.n2.apply(b.x.data() + static_cast<size_t>(p) * D, b.y.data() + static_cast<size_t>(p) * D);
            b.qr.quantize_rows(b.y.data(), L, D);
            linear_mm_quant_rows(b.qr, l.cq, b.q.data());
            for (int p = 0; p < L; ++p) {
                attend_single(
                    b.q.data() + static_cast<size_t>(p) * D,
                    e.ck[li].data(), e.cv[li].data(), S,
                    e.pad_bias.data(), heads, D,
                    b.a.data() + static_cast<size_t>(p) * D, b.sc.data());
            }
            b.qr.quantize_rows(b.a.data(), L, D);
            linear_mm_quant_rows(b.qr, l.co, b.tmp.data());
            add_inplace(b.x.data(), b.tmp.data(), L * D);

            for (int p = 0; p < L; ++p) l.n3.apply(b.x.data() + static_cast<size_t>(p) * D, b.y.data() + static_cast<size_t>(p) * D);
            b.qr.quantize_rows(b.y.data(), L, D);
            linear_mm_quant_rows(b.qr, l.fa, b.ff.data());
            gelu_inplace(b.ff.data(), L * ff_dim);
            b.qr.quantize_rows(b.ff.data(), L, ff_dim);
            linear_mm_quant_rows(b.qr, l.fb, b.tmp.data());
            add_inplace(b.x.data(), b.tmp.data(), L * D);
        }

        if (cancel.cancelled()) return false;
        for (int p = 0; p < L; ++p) nd.apply(b.x.data() + static_cast<size_t>(p) * D, b.y.data() + static_cast<size_t>(p) * D);
        if (out.is_f32) {
            linear_mm_f32(b.y.data(), L, out, logp_out);
        } else {
            b.qr.quantize_rows(b.y.data(), L, D);
            linear_mm_quant_rows(b.qr, out, logp_out);
        }
        for (int p = 0; p < L; ++p) {
            log_softmax_inplace(logp_out + static_cast<size_t>(p) * n_tgt, n_tgt);
        }
        return true;
    }

    // Batched active-beam decoder step at position `pos` across `B` active beams.
    // Uses per-beam dynamic quantization -> 100% bit-identical to B calls to step(),
    // while sharing every weight read across beams via 2x4 SIMD microkernels.
    bool step_beam_batch(
        const EncState& e, std::vector<DecState>& states,
        const int* beam_idx, const int32_t* tokens, int B, int pos,
        float* logp_out, CancelToken cancel = {}) const
    {
        if (B <= 0) return true;
        if (B == 1) {
            return step(e, states[beam_idx[0]], tokens[0], pos, score_scratch, logp_out, cancel);
        }
        const int S = static_cast<int>(e.src_ids.size());
        auto& b = batch_scratch;
        b.ensure(B, D, ff_dim, n_tgt, std::max(S, pos + 1));

        const float sqrt_d = std::sqrt(static_cast<float>(D));
        const float* pw = tp + static_cast<size_t>(std::min(pos, max_tgt_pos - 1)) * D;
        for (int i = 0; i < B; ++i) {
            int tid = (tokens[i] >= 0 && tokens[i] < n_tgt) ? tokens[i] : 0;
            const float* tw = te + static_cast<size_t>(tid) * D;
            float* dst = b.x.data() + static_cast<size_t>(i) * D;
            for (int j = 0; j < D; ++j) dst[j] = tw[j] * sqrt_d + pw[j];
        }

        const size_t pos_off = static_cast<size_t>(pos) * D;
        for (int li = 0; li < n_dec; ++li) {
            if (cancel.cancelled()) return false;
            const auto& l = dec[li];
            for (int i = 0; i < B; ++i) l.n1.apply(b.x.data() + static_cast<size_t>(i) * D, b.y.data() + static_cast<size_t>(i) * D);
            b.qr.quantize_rows(b.y.data(), B, D);
            linear_mm_quant_rows(b.qr, l.sq, b.q.data());
            linear_mm_quant_rows(b.qr, l.sk, b.k.data());
            linear_mm_quant_rows(b.qr, l.sv, b.v.data());
            for (int i = 0; i < B; ++i) {
                auto& st = states[beam_idx[i]];
                std::memcpy(st.k[li].data() + pos_off, b.k.data() + static_cast<size_t>(i) * D, static_cast<size_t>(D) * sizeof(float));
                std::memcpy(st.v[li].data() + pos_off, b.v.data() + static_cast<size_t>(i) * D, static_cast<size_t>(D) * sizeof(float));
                attend_single(
                    b.q.data() + static_cast<size_t>(i) * D,
                    st.k[li].data(), st.v[li].data(), pos + 1,
                    nullptr, heads, D,
                    b.a.data() + static_cast<size_t>(i) * D, b.sc.data());
            }
            b.qr.quantize_rows(b.a.data(), B, D);
            linear_mm_quant_rows(b.qr, l.so, b.tmp.data());
            add_inplace(b.x.data(), b.tmp.data(), B * D);

            for (int i = 0; i < B; ++i) l.n2.apply(b.x.data() + static_cast<size_t>(i) * D, b.y.data() + static_cast<size_t>(i) * D);
            b.qr.quantize_rows(b.y.data(), B, D);
            linear_mm_quant_rows(b.qr, l.cq, b.q.data());
            for (int i = 0; i < B; ++i) {
                attend_single(
                    b.q.data() + static_cast<size_t>(i) * D,
                    e.ck[li].data(), e.cv[li].data(), S,
                    e.pad_bias.data(), heads, D,
                    b.a.data() + static_cast<size_t>(i) * D, b.sc.data());
            }
            b.qr.quantize_rows(b.a.data(), B, D);
            linear_mm_quant_rows(b.qr, l.co, b.tmp.data());
            add_inplace(b.x.data(), b.tmp.data(), B * D);

            for (int i = 0; i < B; ++i) l.n3.apply(b.x.data() + static_cast<size_t>(i) * D, b.y.data() + static_cast<size_t>(i) * D);
            b.qr.quantize_rows(b.y.data(), B, D);
            linear_mm_quant_rows(b.qr, l.fa, b.ff.data());
            gelu_inplace(b.ff.data(), B * ff_dim);
            b.qr.quantize_rows(b.ff.data(), B, ff_dim);
            linear_mm_quant_rows(b.qr, l.fb, b.tmp.data());
            add_inplace(b.x.data(), b.tmp.data(), B * D);
        }

        if (cancel.cancelled()) return false;
        for (int i = 0; i < B; ++i) nd.apply(b.x.data() + static_cast<size_t>(i) * D, b.y.data() + static_cast<size_t>(i) * D);
        if (out.is_f32) {
            linear_mm_f32(b.y.data(), B, out, logp_out);
        } else {
            b.qr.quantize_rows(b.y.data(), B, D);
            linear_mm_quant_rows(b.qr, out, logp_out);
        }
        for (int i = 0; i < B; ++i) {
            log_softmax_inplace(logp_out + static_cast<size_t>(i) * n_tgt, n_tgt);
        }
        return true;
    }

    // Full teacher-forced logp [L, V] for parity verification
    std::vector<float> decode_full(const EncState& e, const int32_t* tgt_ids, int L) const {
        std::vector<float> res(static_cast<size_t>(L) * n_tgt);
        DecState st;
        st.init(n_dec, std::max(max_tgt_pos, L), D);
        step_causal_batch(e, st, tgt_ids, 0, L, res.data());
        return res;
    }

    // Zero-copy prefix-sorted KV-cached teacher-forced candidate scoring (flat-packed input)
    bool score_flat(
        const EncState& e,
        const int32_t* flat_ids, const int32_t* offsets, int M,
        float* out_scores, CancelToken cancel = {}) const
    {
        for (int i = 0; i < M; ++i) out_scores[i] = -1e9f;
        if (M <= 0) return true;
        if (cancel.cancelled()) return false;

        std::vector<int> order(M);
        for (int i = 0; i < M; ++i) order[i] = i;
        std::sort(order.begin(), order.end(), [&](int a, int b) {
            const int32_t* pa = flat_ids + offsets[a];
            const int32_t* pb = flat_ids + offsets[b];
            const int la = offsets[a + 1] - offsets[a];
            const int lb = offsets[b + 1] - offsets[b];
            const int lm = std::min(la, lb);
            for (int k = 0; k < lm; ++k) {
                if (pa[k] != pb[k]) return pa[k] < pb[k];
            }
            return la < lb;
        });

        auto& st = score_dec;
        st.init(n_dec, max_tgt_pos, D);
        if (score_lp.size() < static_cast<size_t>(max_tgt_pos) * n_tgt) {
            score_lp.resize(static_cast<size_t>(max_tgt_pos) * n_tgt, 0.0f);
        }

        const int32_t* prev_ptr = nullptr;
        int prev_len = 0;

        for (int ci : order) {
            if (cancel.cancelled()) return false;
            const int32_t* t = flat_ids + offsets[ci];
            const int tlen = offsets[ci + 1] - offsets[ci];
            if (tlen < 2 || tlen > max_tgt_pos) continue;
            const int steps = tlen - 1;
            int common = 0;
            if (prev_ptr) {
                const int lim = std::min(prev_len, steps);
                while (common < lim && prev_ptr[common] == t[common]) ++common;
            }
            const int rem = steps - common;
            if (rem > 0) {
                if (!step_causal_batch(e, st, t + common, common, rem, score_lp.data() + static_cast<size_t>(common) * n_tgt, cancel)) {
                    return false;
                }
            }
            prev_ptr = t;
            prev_len = steps;

            float s = 0.0f;
            for (int j = 0; j < steps; ++j) {
                int32_t nxt = t[j + 1];
                if (nxt < 0 || nxt >= n_tgt) { s = -1e9f; break; }
                s += score_lp[static_cast<size_t>(j) * n_tgt + nxt];
            }
            out_scores[ci] = s;
        }
        return true;
    }

    // Convenience vector wrapper for CLI / tests
    std::vector<float> score(const EncState& e, const std::vector<std::vector<int32_t>>& seqs) const {
        const int M = static_cast<int>(seqs.size());
        std::vector<float> res(M, -1e9f);
        if (M == 0) return res;
        std::vector<int32_t> flat;
        std::vector<int32_t> off(M + 1, 0);
        for (int i = 0; i < M; ++i) {
            flat.insert(flat.end(), seqs[i].begin(), seqs[i].end());
            off[i + 1] = static_cast<int32_t>(flat.size());
        }
        score_flat(e, flat.data(), off.data(), M, res.data());
        return res;
    }

    // KV-cached batched beam search (zero per-call KV-pool allocations)
    std::vector<BeamResult> beam(const EncState& e, int K, int max_steps = 34, CancelToken cancel = {}, bool* out_cancelled = nullptr) const {
        if (out_cancelled) *out_cancelled = false;
        if (K <= 0) return {};
        if (cancel.cancelled()) {
            if (out_cancelled) *out_cancelled = true;
            return {};
        }
        const int V = n_tgt;
        const int steps = std::min(max_steps, max_tgt_pos - 1);
        auto& bs = beam_scratch;
        bs.ensure(K, n_dec, max_tgt_pos, D);

        for (int b = 0; b < K; ++b) {
            bs.ys[b].assign(1, 1);
            bs.sc[b] = (b == 0) ? 0.0f : -1e9f;
            bs.fin[b] = 0;
        }

        struct Cand { float s; int b; int v; };
        std::vector<Cand> cand;
        cand.reserve(static_cast<size_t>(K) * V);
        auto cmp = [V](const Cand& a, const Cand& b) {
            if (a.s != b.s) return a.s > b.s;
            return (a.b * V + a.v) < (b.b * V + b.v);
        };

        batch_scratch.ensure(K, D, ff_dim, V, std::max(static_cast<int>(e.src_ids.size()), max_tgt_pos));

        for (int step_idx = 0; step_idx < steps; ++step_idx) {
            if (cancel.cancelled()) {
                if (out_cancelled) *out_cancelled = true;
                return {};
            }
            const int pos = static_cast<int>(bs.ys[0].size()) - 1;
            const size_t prefix_floats = static_cast<size_t>(pos + 1) * D;
            cand.clear();
            bs.active.clear();
            bs.active_toks.clear();

            for (int b = 0; b < K; ++b) {
                if (bs.fin[b]) {
                    cand.push_back({bs.sc[b], b, 0});
                    continue;
                }
                if (bs.sc[b] < -5e8f) continue;
                bs.active.push_back(b);
                bs.active_toks.push_back(bs.ys[b][pos]);
            }
            const int n_act = static_cast<int>(bs.active.size());
            if (n_act > 0) {
                if (!step_beam_batch(e, bs.cur, bs.active.data(), bs.active_toks.data(), n_act, pos, batch_scratch.lp.data(), cancel)) {
                    if (out_cancelled) *out_cancelled = true;
                    return {};
                }
                for (int ai = 0; ai < n_act; ++ai) {
                    const int b = bs.active[ai];
                    const float base_s = bs.sc[b];
                    const float* lp = batch_scratch.lp.data() + static_cast<size_t>(ai) * V;
                    for (int v = 2; v < V; ++v) {
                        cand.push_back({base_s + lp[v], b, v});
                    }
                }
            }
            if (cand.empty()) break;
            const int n = std::min(K, static_cast<int>(cand.size()));
            if (static_cast<int>(cand.size()) > n) {
                std::nth_element(cand.begin(), cand.begin() + (n - 1), cand.end(), cmp);
            }
            std::sort(cand.begin(), cand.begin() + n, cmp);

            for (int nb = 0; nb < n; ++nb) {
                const auto& c = cand[nb];
                bs.nys[nb] = bs.ys[c.b];
                bs.nys[nb].push_back(c.v);
                uint8_t is_fin = (bs.fin[c.b] || c.v == 2) ? 1 : 0;
                if (!is_fin) bs.nxt[nb].copy_prefix_from(bs.cur[c.b], prefix_floats);
                bs.nfin[nb] = is_fin;
                bs.nsc[nb] = c.s;
            }
            for (int nb = n; nb < K; ++nb) {
                bs.nys[nb] = bs.ys[0];
                bs.nys[nb].push_back(0);
                bs.nfin[nb] = 1;
                bs.nsc[nb] = -1e9f;
            }
            std::swap(bs.ys, bs.nys);
            std::swap(bs.cur, bs.nxt);
            std::swap(bs.fin, bs.nfin);
            std::swap(bs.sc, bs.nsc);
            bool all_fin = true;
            for (int b = 0; b < K; ++b) if (!bs.fin[b]) { all_fin = false; break; }
            if (all_fin) break;
        }

        std::vector<BeamResult> out_res;
        for (int b = 0; b < K; ++b) {
            if (bs.sc[b] <= -1e8f) continue;
            std::vector<int32_t> w;
            for (size_t i = 1; i < bs.ys[b].size(); ++i) {
                int32_t t = bs.ys[b][i];
                if (t == 0 || t == 2) break;
                w.push_back(t);
            }
            if (w.empty()) continue;
            bool dup = false;
            for (const auto& ex : out_res) if (ex.ids == w) { dup = true; break; }
            if (!dup) out_res.push_back({std::move(w), bs.sc[b]});
        }
        return out_res;
    }

private:
    bool init_from_gguf(std::string& err) {
        if (gguf.get_str("general.architecture") != "tlm_seq2seq") {
            err = "unexpected architecture: " + gguf.get_str("general.architecture");
            return false;
        }
        D = static_cast<int>(gguf.get_u32("tlm.d_model"));
        heads = static_cast<int>(gguf.get_u32("tlm.n_heads"));
        n_enc = static_cast<int>(gguf.get_u32("tlm.n_enc_layers"));
        n_dec = static_cast<int>(gguf.get_u32("tlm.n_dec_layers"));
        ff_dim = static_cast<int>(gguf.get_u32("tlm.ff_dim"));
        n_src = static_cast<int>(gguf.get_u32("tlm.n_src"));
        n_tgt = static_cast<int>(gguf.get_u32("tlm.n_tgt"));
        max_src_pos = static_cast<int>(gguf.get_u32("tlm.max_src_pos"));
        max_tgt_pos = static_cast<int>(gguf.get_u32("tlm.max_tgt_pos"));
        if (D <= 0 || heads <= 0 || D % heads != 0 || n_enc <= 0 || n_dec <= 0) {
            err = "invalid Seq2Seq hyperparameters";
            return false;
        }

        auto get_f32 = [&](const std::string& nm, const float*& ptr) -> bool {
            const auto* t = gguf.find(nm);
            if (!t || t->type != GGML_TYPE_F32) { err = "missing f32 tensor " + nm; return false; }
            ptr = reinterpret_cast<const float*>(t->ptr);
            return true;
        };
        if (!get_f32("se.weight", se) || !get_f32("sp.weight", sp) ||
            !get_f32("te.weight", te) || !get_f32("tp.weight", tp)) return false;
        if (!ne.load(gguf, "ne", D, err) || !nd.load(gguf, "nd", D, err) ||
            !out.load(gguf, "out", err)) return false;

        enc.resize(n_enc);
        for (int l = 0; l < n_enc; ++l) {
            std::string p = "enc." + std::to_string(l);
            if (!enc[l].n1.load(gguf, p + ".n1", D, err) ||
                !enc[l].n2.load(gguf, p + ".n2", D, err) ||
                !enc[l].q.load(gguf, p + ".att.q", err) ||
                !enc[l].k.load(gguf, p + ".att.k", err) ||
                !enc[l].v.load(gguf, p + ".att.v", err) ||
                !enc[l].o.load(gguf, p + ".att.o", err) ||
                !enc[l].fa.load(gguf, p + ".ff.a", err) ||
                !enc[l].fb.load(gguf, p + ".ff.b", err)) return false;
        }
        dec.resize(n_dec);
        for (int l = 0; l < n_dec; ++l) {
            std::string p = "dec." + std::to_string(l);
            if (!dec[l].n1.load(gguf, p + ".n1", D, err) ||
                !dec[l].n2.load(gguf, p + ".n2", D, err) ||
                !dec[l].n3.load(gguf, p + ".n3", D, err) ||
                !dec[l].sq.load(gguf, p + ".sa.q", err) ||
                !dec[l].sk.load(gguf, p + ".sa.k", err) ||
                !dec[l].sv.load(gguf, p + ".sa.v", err) ||
                !dec[l].so.load(gguf, p + ".sa.o", err) ||
                !dec[l].cq.load(gguf, p + ".ca.q", err) ||
                !dec[l].ck.load(gguf, p + ".ca.k", err) ||
                !dec[l].cv.load(gguf, p + ".ca.v", err) ||
                !dec[l].co.load(gguf, p + ".ca.o", err) ||
                !dec[l].fa.load(gguf, p + ".ff.a", err) ||
                !dec[l].fb.load(gguf, p + ".ff.b", err)) return false;
        }
        return true;
    }
};

// ============================================================================
// Context Scorer Model (ctx.q8_0.gguf)
// ============================================================================
struct CtxBlock {
    LayerNorm ln1, ln2;
    LinearI8 qkv, o, f1, f2;
};

struct CtxScratch {
    std::vector<float> x, mask, y, qkv, q, k, v, a, tmp, ff, sc, c_norm, hh;
    QuantVec qv;

    void ensure(int T, int D, int ff_dim) {
        const size_t td = static_cast<size_t>(T) * D;
        if (x.size() < td) {
            x.resize(td); y.resize(td); qkv.resize(td * 3);
            q.resize(td); k.resize(td); v.resize(td); a.resize(td); tmp.resize(td);
        }
        if (static_cast<int>(mask.size()) < T) { mask.resize(T); sc.resize(T); }
        if (ff.size() < static_cast<size_t>(T) * ff_dim) ff.resize(static_cast<size_t>(T) * ff_dim);
        if (static_cast<int>(c_norm.size()) < D) { c_norm.resize(D); hh.resize(D); }
    }
};

struct CtxModel {
    GGUFFile gguf;
    int D = 96, heads = 4, n_layers = 3, ff_dim = 288, vocab_size = 32768, win_len = 11;
    const int8_t* emb_q = nullptr;
    const float* emb_s = nullptr;
    const float* pos = nullptr;
    const float* cbias = nullptr;
    LayerNorm ln;
    LinearI8 proj;
    std::vector<CtxBlock> blocks;
    mutable CtxScratch scratch;

    bool load_from_buffer(const uint8_t* buf, size_t len, std::string& err) {
        if (!gguf.parse_copy(buf, len, err)) return false;
        return init_from_gguf(err);
    }

    bool load_from_vec(std::vector<uint8_t>&& buf, std::string& err) {
        if (!gguf.parse_move(std::move(buf), err)) return false;
        return init_from_gguf(err);
    }

    bool score(const int32_t* win, const int32_t* cand, int k_cand, float* logits_out, CancelToken cancel = {}) const {
        if (cancel.cancelled()) return false;
        const int T = win_len;
        scratch.ensure(T, D, ff_dim);
        auto& x = scratch.x;
        auto& mask = scratch.mask;
        auto& y = scratch.y;
        auto& qkv = scratch.qkv;
        auto& q = scratch.q;
        auto& k = scratch.k;
        auto& v = scratch.v;
        auto& a = scratch.a;
        auto& tmp = scratch.tmp;
        auto& ff = scratch.ff;
        auto& sc = scratch.sc;
        auto& qv = scratch.qv;

        for (int t = 0; t < T; ++t) {
            int id = (win[t] >= 0 && win[t] < vocab_size) ? win[t] : 0;
            mask[t] = (win[t] == 0) ? -1e9f : 0.0f;
            const int8_t* eq = emb_q + static_cast<size_t>(id) * D;
            const float es = emb_s[id];
            const float* pw = pos + static_cast<size_t>(t) * D;
            float* dst = x.data() + static_cast<size_t>(t) * D;
            for (int j = 0; j < D; ++j) dst[j] = static_cast<float>(eq[j]) * es + pw[j];
        }

        for (const auto& b : blocks) {
            if (cancel.cancelled()) return false;
            for (int t = 0; t < T; ++t) b.ln1.apply(x.data() + static_cast<size_t>(t) * D, y.data() + static_cast<size_t>(t) * D);
            qv.quantize(y.data(), T * D);
            linear_mm_quant(qv, T, b.qkv, qkv.data());
            for (int t = 0; t < T; ++t) {
                const float* row = qkv.data() + static_cast<size_t>(t) * 3 * D;
                std::memcpy(q.data() + static_cast<size_t>(t) * D, row, static_cast<size_t>(D) * sizeof(float));
                std::memcpy(k.data() + static_cast<size_t>(t) * D, row + D, static_cast<size_t>(D) * sizeof(float));
                std::memcpy(v.data() + static_cast<size_t>(t) * D, row + 2 * D, static_cast<size_t>(D) * sizeof(float));
            }
            for (int t = 0; t < T; ++t) {
                attend_single(q.data() + static_cast<size_t>(t) * D, k.data(), v.data(), T, mask.data(), heads, D, a.data() + static_cast<size_t>(t) * D, sc.data());
            }
            qv.quantize(a.data(), T * D);
            linear_mm_quant(qv, T, b.o, tmp.data());
            add_inplace(x.data(), tmp.data(), T * D);

            for (int t = 0; t < T; ++t) b.ln2.apply(x.data() + static_cast<size_t>(t) * D, y.data() + static_cast<size_t>(t) * D);
            qv.quantize(y.data(), T * D);
            linear_mm_quant(qv, T, b.f1, ff.data());
            gelu_inplace(ff.data(), T * ff_dim);
            qv.quantize(ff.data(), T * ff_dim);
            linear_mm_quant(qv, T, b.f2, tmp.data());
            add_inplace(x.data(), tmp.data(), T * D);
        }

        if (cancel.cancelled()) return false;
        // Center token (index 5 = T/2)
        ln.apply(x.data() + static_cast<size_t>(T / 2) * D, scratch.c_norm.data());
        qv.quantize(scratch.c_norm.data(), D);
        linear_mv_quant(qv, proj, scratch.hh.data());

        for (int i = 0; i < k_cand; ++i) {
            int id = (cand[i] >= 0 && cand[i] < vocab_size) ? cand[i] : 1;
            const int8_t* eq = emb_q + static_cast<size_t>(id) * D;
            float s = 0.0f;
            for (int j = 0; j < D; ++j) s += static_cast<float>(eq[j]) * scratch.hh[j];
            logits_out[i] = s * emb_s[id] + cbias[id];
        }
        return true;
    }

private:
    bool init_from_gguf(std::string& err) {
        if (gguf.get_str("general.architecture") != "tlm_ctx") {
            err = "unexpected architecture: " + gguf.get_str("general.architecture");
            return false;
        }
        D = static_cast<int>(gguf.get_u32("tlm.d_model"));
        heads = static_cast<int>(gguf.get_u32("tlm.n_heads"));
        n_layers = static_cast<int>(gguf.get_u32("tlm.n_layers"));
        ff_dim = static_cast<int>(gguf.get_u32("tlm.ff_dim"));
        vocab_size = static_cast<int>(gguf.get_u32("tlm.vocab_size"));
        win_len = static_cast<int>(gguf.get_u32("tlm.win_len"));

        const auto* teq = gguf.find("emb.weight");
        const auto* tes = gguf.find("emb.scale");
        const auto* tpos = gguf.find("pos.weight");
        const auto* tcb = gguf.find("cbias");
        if (!teq || !tes || !tpos || !tcb || teq->type != GGML_TYPE_I8 ||
            tes->type != GGML_TYPE_F32 || tpos->type != GGML_TYPE_F32 || tcb->type != GGML_TYPE_F32) {
            err = "missing/invalid ctx embedding tensors";
            return false;
        }
        emb_q = reinterpret_cast<const int8_t*>(teq->ptr);
        emb_s = reinterpret_cast<const float*>(tes->ptr);
        pos = reinterpret_cast<const float*>(tpos->ptr);
        cbias = reinterpret_cast<const float*>(tcb->ptr);

        if (!ln.load(gguf, "ln", D, err) || !proj.load(gguf, "proj", err)) return false;
        blocks.resize(n_layers);
        for (int l = 0; l < n_layers; ++l) {
            std::string p = "blocks." + std::to_string(l);
            if (!blocks[l].ln1.load(gguf, p + ".ln1", D, err) ||
                !blocks[l].ln2.load(gguf, p + ".ln2", D, err) ||
                !blocks[l].qkv.load(gguf, p + ".qkv", err) ||
                !blocks[l].o.load(gguf, p + ".o", err) ||
                !blocks[l].f1.load(gguf, p + ".f1", err) ||
                !blocks[l].f2.load(gguf, p + ".f2", err)) return false;
        }
        return true;
    }
};

} // namespace tlm_gguf
