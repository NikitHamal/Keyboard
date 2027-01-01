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
using gguf_common::GGML_TYPE_Q4_0;
using gguf_common::GGML_TYPE_Q8_0;
using gguf_common::GGML_TYPE_I8;
using gguf_common::QK_BLOCK;
using gguf_common::BlockQ8_0;
using gguf_common::BlockQ4_0;
using gguf_common::fp16_to_f32;
using gguf_common::f32_to_fp16;
using gguf_common::quantize_row_q8_0;
using gguf_common::quantize_row_q4_0;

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

inline void pack_i16_to_s8_bias128(const int16_t* src, int8_t* dst, int n) noexcept {
#if defined(TLM_USE_NEON)
    const uint8x16_t v128 = vdupq_n_u8(0x80u);
    int i = 0;
    for (; i + 16 <= n; i += 16) {
        uint8x8_t lo = vmovn_u16(vreinterpretq_u16_s16(vld1q_s16(src + i)));
        uint8x8_t hi = vmovn_u16(vreinterpretq_u16_s16(vld1q_s16(src + i + 8)));
        vst1q_s8(dst + i, vreinterpretq_s8_u8(veorq_u8(vcombine_u8(lo, hi), v128)));
    }
    for (; i < n; ++i) dst[i] = static_cast<int8_t>(static_cast<int32_t>(src[i]) - 128);
#else
    for (int i = 0; i < n; ++i) dst[i] = static_cast<int8_t>(static_cast<int32_t>(src[i]) - 128);
#endif
}

struct QuantVec {
    std::vector<int16_t> q;
#if defined(TLM_USE_NEON) && (defined(__ARM_FEATURE_DOTPROD) || defined(TLM_NEON_RUNTIME_DOTPROD))
    std::vector<int8_t> q_s8; // pre-biased (q[k] - 128) for zero-bias-loop SDOT
#endif
    float scale = 1.0f;
    int32_t zp = 0;
    int len = 0;

    inline void quantize(const float* x, int n) {
        if (static_cast<int>(q.size()) < n) q.resize(n);
        len = n;
        quantize_u8_to_i16(x, n, q.data(), scale, zp);
#if defined(TLM_USE_NEON) && defined(__ARM_FEATURE_DOTPROD)
        if (static_cast<int>(q_s8.size()) < n) q_s8.resize(n);
        pack_i16_to_s8_bias128(q.data(), q_s8.data(), n);
#elif defined(TLM_USE_NEON) && defined(TLM_NEON_RUNTIME_DOTPROD)
        if (neon_has_dotprod()) {
            if (static_cast<int>(q_s8.size()) < n) q_s8.resize(n);
            pack_i16_to_s8_bias128(q.data(), q_s8.data(), n);
        }
#endif
    }
};

struct QuantRows {
    std::vector<int16_t> q;
#if defined(TLM_USE_NEON) && (defined(__ARM_FEATURE_DOTPROD) || defined(TLM_NEON_RUNTIME_DOTPROD))
    std::vector<int8_t> q_s8;
#endif
    std::vector<float> scale;
    std::vector<int32_t> zp;
    int M = 0;
    int K = 0;

    inline void quantize_rows(const float* x, int rows, int cols) {
        M = rows;
        K = cols;
        const size_t total = static_cast<size_t>(rows) * cols;
        if (q.size() < total) q.resize(total);
        if (static_cast<int>(scale.size()) < rows) {
            scale.resize(rows);
            zp.resize(rows);
        }
        for (int m = 0; m < rows; ++m) {
            quantize_u8_to_i16(x + static_cast<size_t>(m) * cols, cols, q.data() + static_cast<size_t>(m) * cols, scale[m], zp[m]);
        }
#if defined(TLM_USE_NEON) && defined(__ARM_FEATURE_DOTPROD)
        if (q_s8.size() < total) q_s8.resize(total);
        pack_i16_to_s8_bias128(q.data(), q_s8.data(), static_cast<int>(total));
#elif defined(TLM_USE_NEON) && defined(TLM_NEON_RUNTIME_DOTPROD)
        if (neon_has_dotprod()) {
            if (q_s8.size() < total) q_s8.resize(total);
            pack_i16_to_s8_bias128(q.data(), q_s8.data(), static_cast<int>(total));
        }
#endif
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
inline int32_t hsum_epi32_256(__m256i v) {
    __m128i lo = _mm256_castsi256_si128(v);
    __m128i hi = _mm256_extracti128_si256(v, 1);
    __m128i s = _mm_add_epi32(lo, hi);
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, 0x4E));
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, 0xB1));
    return _mm_cvtsi128_si32(s);
}

inline float hsum_ps_256(__m256 acc) {
    __m128 lo = _mm256_castps256_ps128(acc);
    __m128 hi = _mm256_extractf128_ps(acc, 1);
    __m128 s = _mm_add_ps(lo, hi);
    s = _mm_add_ps(s, _mm_movehl_ps(s, s));
    s = _mm_add_ss(s, _mm_shuffle_ps(s, s, 1));
    return _mm_cvtss_f32(s);
}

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

// Dedicated 3 rows of A x 2 rows of B: 6 acc + 2 B + 1 A = 9 YMM regs (zero wasted 4th row!)
inline void dot_i16_i8_3x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2,
    const int8_t* b0, const int8_t* b1, int K, int32_t out[3][2])
{
    __m256i c00 = _mm256_setzero_si256(), c01 = _mm256_setzero_si256();
    __m256i c10 = _mm256_setzero_si256(), c11 = _mm256_setzero_si256();
    __m256i c20 = _mm256_setzero_si256(), c21 = _mm256_setzero_si256();
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        __m256i vb0 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b0 + k)));
        __m256i vb1 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b1 + k)));
        __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a0 + k));
        c00 = _mm256_add_epi32(c00, _mm256_madd_epi16(va, vb0));
        c01 = _mm256_add_epi32(c01, _mm256_madd_epi16(va, vb1));
        va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a1 + k));
        c10 = _mm256_add_epi32(c10, _mm256_madd_epi16(va, vb0));
        c11 = _mm256_add_epi32(c11, _mm256_madd_epi16(va, vb1));
        va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a2 + k));
        c20 = _mm256_add_epi32(c20, _mm256_madd_epi16(va, vb0));
        c21 = _mm256_add_epi32(c21, _mm256_madd_epi16(va, vb1));
    }
    const int16_t* as[3] = {a0, a1, a2};
    const int8_t* bs[2] = {b0, b1};
    __m256i cs[3][2] = {{c00, c01}, {c10, c11}, {c20, c21}};
    for (int r = 0; r < 3; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_epi32_256(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

// Single-pass 5 rows of A x 2 rows of B: 10 acc + 2 B + 1 A = 13 YMM regs (zero spills, zero scalar 5th row!)
inline void dot_i16_i8_5x2(
    const int16_t* a0, const int16_t* a1, const int16_t* a2, const int16_t* a3, const int16_t* a4,
    const int8_t* b0, const int8_t* b1, int K, int32_t out[5][2])
{
    __m256i c00 = _mm256_setzero_si256(), c01 = _mm256_setzero_si256();
    __m256i c10 = _mm256_setzero_si256(), c11 = _mm256_setzero_si256();
    __m256i c20 = _mm256_setzero_si256(), c21 = _mm256_setzero_si256();
    __m256i c30 = _mm256_setzero_si256(), c31 = _mm256_setzero_si256();
    __m256i c40 = _mm256_setzero_si256(), c41 = _mm256_setzero_si256();
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        __m256i vb0 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b0 + k)));
        __m256i vb1 = _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(b1 + k)));
        __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a0 + k));
        c00 = _mm256_add_epi32(c00, _mm256_madd_epi16(va, vb0));
        c01 = _mm256_add_epi32(c01, _mm256_madd_epi16(va, vb1));
        va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a1 + k));
        c10 = _mm256_add_epi32(c10, _mm256_madd_epi16(va, vb0));
        c11 = _mm256_add_epi32(c11, _mm256_madd_epi16(va, vb1));
        va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a2 + k));
        c20 = _mm256_add_epi32(c20, _mm256_madd_epi16(va, vb0));
        c21 = _mm256_add_epi32(c21, _mm256_madd_epi16(va, vb1));
        va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a3 + k));
        c30 = _mm256_add_epi32(c30, _mm256_madd_epi16(va, vb0));
        c31 = _mm256_add_epi32(c31, _mm256_madd_epi16(va, vb1));
        va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a4 + k));
        c40 = _mm256_add_epi32(c40, _mm256_madd_epi16(va, vb0));
        c41 = _mm256_add_epi32(c41, _mm256_madd_epi16(va, vb1));
    }
    const int16_t* as[5] = {a0, a1, a2, a3, a4};
    const int8_t* bs[2] = {b0, b1};
    __m256i cs[5][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}, {c40, c41}};
    for (int r = 0; r < 5; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_epi32_256(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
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

// ============================================================================
// Zero-bias-loop ARMv8.2 SDOT kernels on pre-biased int8 activations (a_s8 = a - 128).
// Eliminates the inner-loop `vdotq_s32(sb, vones, vb)` pass and halves activation bandwidth;
// caller folds `(zp - 128) * row_sum[n]` once outside the K-loop for bit-exact parity!
// ============================================================================
#if defined(TLM_NEON_RUNTIME_DOTPROD)
#define TLM_S8_SDOT_ATTR TLM_DOTPROD_ATTR
#else
#define TLM_S8_SDOT_ATTR
#endif

inline TLM_S8_SDOT_ATTR int32_t dot_s8_i8_1x1_sdot(const int8_t* a, const int8_t* b, int K) {
    int32x4_t c0 = vdupq_n_s32(0), c1 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 32 <= K; k += 32) {
        c0 = vdotq_s32(c0, vld1q_s8(a + k), vld1q_s8(b + k));
        c1 = vdotq_s32(c1, vld1q_s8(a + k + 16), vld1q_s8(b + k + 16));
    }
    for (; k + 16 <= K; k += 16) {
        c0 = vdotq_s32(c0, vld1q_s8(a + k), vld1q_s8(b + k));
    }
    int32_t s = hsum_s32_neon(vaddq_s32(c0, c1));
    for (; k < K; ++k) s += static_cast<int32_t>(a[k]) * static_cast<int32_t>(b[k]);
    return s;
}

inline TLM_S8_SDOT_ATTR void dot_s8_i8_1x4_sdot(
    const int8_t* a,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[4])
{
    int32x4_t c0 = vdupq_n_s32(0), c1 = vdupq_n_s32(0), c2 = vdupq_n_s32(0), c3 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t va = vld1q_s8(a + k);
        c0 = vdotq_s32(c0, va, vld1q_s8(b0 + k));
        c1 = vdotq_s32(c1, va, vld1q_s8(b1 + k));
        c2 = vdotq_s32(c2, va, vld1q_s8(b2 + k));
        c3 = vdotq_s32(c3, va, vld1q_s8(b3 + k));
    }
    int32_t s0 = hsum_s32_neon(c0), s1 = hsum_s32_neon(c1);
    int32_t s2 = hsum_s32_neon(c2), s3 = hsum_s32_neon(c3);
    for (; k < K; ++k) {
        int32_t ak = a[k];
        s0 += ak * b0[k]; s1 += ak * b1[k]; s2 += ak * b2[k]; s3 += ak * b3[k];
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}

inline TLM_S8_SDOT_ATTR void dot_s8_i8_2x4_sdot(
    const int8_t* a0, const int8_t* a1,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[2][4])
{
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0), c02 = vdupq_n_s32(0), c03 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0), c12 = vdupq_n_s32(0), c13 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t va0 = vld1q_s8(a0 + k), va1 = vld1q_s8(a1 + k);
        int8x16_t vb0 = vld1q_s8(b0 + k);
        c00 = vdotq_s32(c00, va0, vb0); c10 = vdotq_s32(c10, va1, vb0);
        int8x16_t vb1 = vld1q_s8(b1 + k);
        c01 = vdotq_s32(c01, va0, vb1); c11 = vdotq_s32(c11, va1, vb1);
        int8x16_t vb2 = vld1q_s8(b2 + k);
        c02 = vdotq_s32(c02, va0, vb2); c12 = vdotq_s32(c12, va1, vb2);
        int8x16_t vb3 = vld1q_s8(b3 + k);
        c03 = vdotq_s32(c03, va0, vb3); c13 = vdotq_s32(c13, va1, vb3);
    }
    const int8_t* as[2] = {a0, a1};
    const int8_t* bs[4] = {b0, b1, b2, b3};
    int32x4_t cs[2][4] = {{c00, c01, c02, c03}, {c10, c11, c12, c13}};
    for (int r = 0; r < 2; ++r)
        for (int c = 0; c < 4; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

inline TLM_S8_SDOT_ATTR void dot_s8_i8_3x2_sdot(
    const int8_t* a0, const int8_t* a1, const int8_t* a2,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[3][2])
{
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t vb0 = vld1q_s8(b0 + k), vb1 = vld1q_s8(b1 + k);
        int8x16_t va = vld1q_s8(a0 + k);
        c00 = vdotq_s32(c00, va, vb0); c01 = vdotq_s32(c01, va, vb1);
        va = vld1q_s8(a1 + k);
        c10 = vdotq_s32(c10, va, vb0); c11 = vdotq_s32(c11, va, vb1);
        va = vld1q_s8(a2 + k);
        c20 = vdotq_s32(c20, va, vb0); c21 = vdotq_s32(c21, va, vb1);
    }
    const int8_t* as[3] = {a0, a1, a2};
    const int8_t* bs[2] = {b0, b1};
    int32x4_t cs[3][2] = {{c00, c01}, {c10, c11}, {c20, c21}};
    for (int r = 0; r < 3; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

// 4 rows of A x 4 rows of B: 16 acc + 4 va + 4 vb = 24 of 32 AArch64 NEON regs (zero spills!)
inline TLM_S8_SDOT_ATTR void dot_s8_i8_4x4_sdot(
    const int8_t* a0, const int8_t* a1, const int8_t* a2, const int8_t* a3,
    const int8_t* b0, const int8_t* b1, const int8_t* b2, const int8_t* b3,
    int K, int32_t out[4][4])
{
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0), c02 = vdupq_n_s32(0), c03 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0), c12 = vdupq_n_s32(0), c13 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0), c22 = vdupq_n_s32(0), c23 = vdupq_n_s32(0);
    int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0), c32 = vdupq_n_s32(0), c33 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t va0 = vld1q_s8(a0 + k), va1 = vld1q_s8(a1 + k);
        int8x16_t va2 = vld1q_s8(a2 + k), va3 = vld1q_s8(a3 + k);
        int8x16_t vb0 = vld1q_s8(b0 + k);
        c00 = vdotq_s32(c00, va0, vb0); c10 = vdotq_s32(c10, va1, vb0);
        c20 = vdotq_s32(c20, va2, vb0); c30 = vdotq_s32(c30, va3, vb0);
        int8x16_t vb1 = vld1q_s8(b1 + k);
        c01 = vdotq_s32(c01, va0, vb1); c11 = vdotq_s32(c11, va1, vb1);
        c21 = vdotq_s32(c21, va2, vb1); c31 = vdotq_s32(c31, va3, vb1);
        int8x16_t vb2 = vld1q_s8(b2 + k);
        c02 = vdotq_s32(c02, va0, vb2); c12 = vdotq_s32(c12, va1, vb2);
        c22 = vdotq_s32(c22, va2, vb2); c32 = vdotq_s32(c32, va3, vb2);
        int8x16_t vb3 = vld1q_s8(b3 + k);
        c03 = vdotq_s32(c03, va0, vb3); c13 = vdotq_s32(c13, va1, vb3);
        c23 = vdotq_s32(c23, va2, vb3); c33 = vdotq_s32(c33, va3, vb3);
    }
    const int8_t* as[4] = {a0, a1, a2, a3};
    const int8_t* bs[4] = {b0, b1, b2, b3};
    int32x4_t cs[4][4] = {
        {c00, c01, c02, c03}, {c10, c11, c12, c13},
        {c20, c21, c22, c23}, {c30, c31, c32, c33}
    };
    for (int r = 0; r < 4; ++r)
        for (int c = 0; c < 4; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

inline TLM_S8_SDOT_ATTR void dot_s8_i8_4x2_sdot(
    const int8_t* a0, const int8_t* a1, const int8_t* a2, const int8_t* a3,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[4][2])
{
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
    int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t vb0 = vld1q_s8(b0 + k), vb1 = vld1q_s8(b1 + k);
        int8x16_t va = vld1q_s8(a0 + k);
        c00 = vdotq_s32(c00, va, vb0); c01 = vdotq_s32(c01, va, vb1);
        va = vld1q_s8(a1 + k);
        c10 = vdotq_s32(c10, va, vb0); c11 = vdotq_s32(c11, va, vb1);
        va = vld1q_s8(a2 + k);
        c20 = vdotq_s32(c20, va, vb0); c21 = vdotq_s32(c21, va, vb1);
        va = vld1q_s8(a3 + k);
        c30 = vdotq_s32(c30, va, vb0); c31 = vdotq_s32(c31, va, vb1);
    }
    const int8_t* as[4] = {a0, a1, a2, a3};
    const int8_t* bs[2] = {b0, b1};
    int32x4_t cs[4][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}};
    for (int r = 0; r < 4; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}

inline TLM_S8_SDOT_ATTR void dot_s8_i8_5x2_sdot(
    const int8_t* a0, const int8_t* a1, const int8_t* a2, const int8_t* a3, const int8_t* a4,
    const int8_t* b0, const int8_t* b1,
    int K, int32_t out[5][2])
{
    int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
    int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
    int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
    int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0);
    int32x4_t c40 = vdupq_n_s32(0), c41 = vdupq_n_s32(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        int8x16_t vb0 = vld1q_s8(b0 + k), vb1 = vld1q_s8(b1 + k);
        int8x16_t va = vld1q_s8(a0 + k);
        c00 = vdotq_s32(c00, va, vb0); c01 = vdotq_s32(c01, va, vb1);
        va = vld1q_s8(a1 + k);
        c10 = vdotq_s32(c10, va, vb0); c11 = vdotq_s32(c11, va, vb1);
        va = vld1q_s8(a2 + k);
        c20 = vdotq_s32(c20, va, vb0); c21 = vdotq_s32(c21, va, vb1);
        va = vld1q_s8(a3 + k);
        c30 = vdotq_s32(c30, va, vb0); c31 = vdotq_s32(c31, va, vb1);
        va = vld1q_s8(a4 + k);
        c40 = vdotq_s32(c40, va, vb0); c41 = vdotq_s32(c41, va, vb1);
    }
    const int8_t* as[5] = {a0, a1, a2, a3, a4};
    const int8_t* bs[2] = {b0, b1};
    int32x4_t cs[5][2] = {{c00, c01}, {c10, c11}, {c20, c21}, {c30, c31}, {c40, c41}};
    for (int r = 0; r < 5; ++r)
        for (int c = 0; c < 2; ++c) {
            int32_t s = hsum_s32_neon(cs[r][c]);
            for (int kk = k; kk < K; ++kk) s += static_cast<int32_t>(as[r][kk]) * static_cast<int32_t>(bs[c][kk]);
            out[r][c] = s;
        }
}
#undef TLM_S8_SDOT_ATTR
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
    const float sc = qx.scale * lin.scale;
    const int32_t zp = qx.zp;
#if defined(TLM_USE_NEON) && (defined(__ARM_FEATURE_DOTPROD) || defined(TLM_NEON_RUNTIME_DOTPROD))
#if defined(TLM_NEON_RUNTIME_DOTPROD)
    if (neon_has_dotprod() && !qx.q_s8.empty())
#else
    if (!qx.q_s8.empty())
#endif
    {
        const int8_t* a = qx.q_s8.data();
        const int32_t zp_eff = zp - 128;
        int n = 0;
        for (; n + 4 <= N; n += 4) {
            int32_t acc[4];
            dot_s8_i8_1x4_sdot(
                a,
                lin.w + static_cast<size_t>(n) * K,
                lin.w + static_cast<size_t>(n + 1) * K,
                lin.w + static_cast<size_t>(n + 2) * K,
                lin.w + static_cast<size_t>(n + 3) * K,
                K, acc);
            y[n]     = static_cast<float>(acc[0] - zp_eff * lin.row_sum[n])     * sc + lin.bias[n];
            y[n + 1] = static_cast<float>(acc[1] - zp_eff * lin.row_sum[n + 1]) * sc + lin.bias[n + 1];
            y[n + 2] = static_cast<float>(acc[2] - zp_eff * lin.row_sum[n + 2]) * sc + lin.bias[n + 2];
            y[n + 3] = static_cast<float>(acc[3] - zp_eff * lin.row_sum[n + 3]) * sc + lin.bias[n + 3];
        }
        for (; n < N; ++n) {
            int32_t acc = dot_s8_i8_1x1_sdot(a, lin.w + static_cast<size_t>(n) * K, K);
            y[n] = static_cast<float>(acc - zp_eff * lin.row_sum[n]) * sc + lin.bias[n];
        }
        return;
    }
#endif
    const int16_t* a = qx.q.data();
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

struct UniformQuantPolicy {
    static constexpr bool is_uniform = true;
    const int16_t* base_a;
    const int8_t* base_a_s8;
    float sc;
    int32_t zp;

    UniformQuantPolicy(const QuantVec& qx, float lin_scale)
        : base_a(qx.q.data()),
#if defined(TLM_USE_NEON) && (defined(__ARM_FEATURE_DOTPROD) || defined(TLM_NEON_RUNTIME_DOTPROD))
          base_a_s8(qx.q_s8.empty() ? nullptr : qx.q_s8.data()),
#else
          base_a_s8(nullptr),
#endif
          sc(qx.scale * lin_scale), zp(qx.zp) {}

    inline float scale(int /*m*/) const { return sc; }
    inline int32_t zero_point(int /*m*/) const { return zp; }
};

struct PerRowQuantPolicy {
    static constexpr bool is_uniform = false;
    const int16_t* base_a;
    const int8_t* base_a_s8;
    const float* scales;
    const int32_t* zps;
    float lin_scale;

    PerRowQuantPolicy(const QuantRows& qr, float lsc)
        : base_a(qr.q.data()),
#if defined(TLM_USE_NEON) && (defined(__ARM_FEATURE_DOTPROD) || defined(TLM_NEON_RUNTIME_DOTPROD))
          base_a_s8(qr.q_s8.empty() ? nullptr : qr.q_s8.data()),
#else
          base_a_s8(nullptr),
#endif
          scales(qr.scale.data()), zps(qr.zp.data()), lin_scale(lsc) {}

    inline float scale(int m) const { return scales[m] * lin_scale; }
    inline int32_t zero_point(int m) const { return zps[m]; }
};

template <int R, typename QuantPolicy>
struct QuantTileParams {
    float sc[R];
    int32_t zp[R];

    inline QuantTileParams(const QuantPolicy& policy, int m) {
        for (int r = 0; r < R; ++r) {
            sc[r] = policy.scale(m + r);
            zp[r] = policy.zero_point(m + r);
        }
    }
};

template <int R, typename QuantPolicy>
inline void store_quant_col(
    const QuantTileParams<R, QuantPolicy>& tp, int col,
    const int32_t acc[R], int32_t rs, float bi, float* const ys[R])
{
    if constexpr (QuantPolicy::is_uniform) {
        const int32_t z = tp.zp[0] * rs;
        const float sc = tp.sc[0];
        for (int r = 0; r < R; ++r) {
            ys[r][col] = static_cast<float>(acc[r] - z) * sc + bi;
        }
    } else {
        for (int r = 0; r < R; ++r) {
            ys[r][col] = static_cast<float>(acc[r] - tp.zp[r] * rs) * tp.sc[r] + bi;
        }
    }
}

template <typename QuantPolicy>
inline void linear_mm_quant_impl(const QuantPolicy& policy, int M, const LinearI8& lin, float* y) {
    const int N = lin.N, K = lin.K;
#if defined(TLM_USE_NEON) && (defined(__ARM_FEATURE_DOTPROD) || defined(TLM_NEON_RUNTIME_DOTPROD))
#if defined(TLM_NEON_RUNTIME_DOTPROD)
    if (neon_has_dotprod() && policy.base_a_s8 != nullptr)
#else
    if (policy.base_a_s8 != nullptr)
#endif
    {
        const int8_t* base_a = policy.base_a_s8;
        int m = 0;
        while (m < M) {
            const int rem = M - m;
            if (rem == 5 || rem == 9 || rem == 10 || (rem >= 13 && (rem & 3) != 0)) {
                const int8_t* a0 = base_a + static_cast<size_t>(m) * K;
                const int8_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
                const int8_t* a2 = base_a + static_cast<size_t>(m + 2) * K;
                const int8_t* a3 = base_a + static_cast<size_t>(m + 3) * K;
                const int8_t* a4 = base_a + static_cast<size_t>(m + 4) * K;
                float* const ys[5] = {
                    y + static_cast<size_t>(m) * N, y + static_cast<size_t>(m + 1) * N,
                    y + static_cast<size_t>(m + 2) * N, y + static_cast<size_t>(m + 3) * N,
                    y + static_cast<size_t>(m + 4) * N
                };
                QuantTileParams<5, QuantPolicy> tp(policy, m);
                for (int r = 0; r < 5; ++r) tp.zp[r] -= 128;
                int n = 0;
                for (; n + 2 <= N; n += 2) {
                    int32_t acc[5][2];
                    dot_s8_i8_5x2_sdot(a0, a1, a2, a3, a4, lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K, K, acc);
                    const int32_t c0[5] = {acc[0][0], acc[1][0], acc[2][0], acc[3][0], acc[4][0]};
                    const int32_t c1[5] = {acc[0][1], acc[1][1], acc[2][1], acc[3][1], acc[4][1]};
                    store_quant_col<5>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                    store_quant_col<5>(tp, n + 1, c1, lin.row_sum[n + 1], lin.bias[n + 1], ys);
                }
                for (; n < N; ++n) {
                    const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                    const int32_t c0[5] = {
                        dot_s8_i8_1x1_sdot(a0, bn, K), dot_s8_i8_1x1_sdot(a1, bn, K),
                        dot_s8_i8_1x1_sdot(a2, bn, K), dot_s8_i8_1x1_sdot(a3, bn, K),
                        dot_s8_i8_1x1_sdot(a4, bn, K)
                    };
                    store_quant_col<5>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                }
                m += 5;
            } else if (rem >= 4) {
                const int8_t* a0 = base_a + static_cast<size_t>(m) * K;
                const int8_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
                const int8_t* a2 = base_a + static_cast<size_t>(m + 2) * K;
                const int8_t* a3 = base_a + static_cast<size_t>(m + 3) * K;
                float* const ys[4] = {
                    y + static_cast<size_t>(m) * N, y + static_cast<size_t>(m + 1) * N,
                    y + static_cast<size_t>(m + 2) * N, y + static_cast<size_t>(m + 3) * N
                };
                QuantTileParams<4, QuantPolicy> tp(policy, m);
                for (int r = 0; r < 4; ++r) tp.zp[r] -= 128;
                int n = 0;
                for (; n + 4 <= N; n += 4) {
                    int32_t acc[4][4];
                    dot_s8_i8_4x4_sdot(
                        a0, a1, a2, a3,
                        lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K,
                        lin.w + static_cast<size_t>(n + 2) * K, lin.w + static_cast<size_t>(n + 3) * K,
                        K, acc);
                    for (int c = 0; c < 4; ++c) {
                        const int32_t cc[4] = {acc[0][c], acc[1][c], acc[2][c], acc[3][c]};
                        store_quant_col<4>(tp, n + c, cc, lin.row_sum[n + c], lin.bias[n + c], ys);
                    }
                }
                for (; n + 2 <= N; n += 2) {
                    int32_t acc[4][2];
                    dot_s8_i8_4x2_sdot(a0, a1, a2, a3, lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K, K, acc);
                    const int32_t c0[4] = {acc[0][0], acc[1][0], acc[2][0], acc[3][0]};
                    const int32_t c1[4] = {acc[0][1], acc[1][1], acc[2][1], acc[3][1]};
                    store_quant_col<4>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                    store_quant_col<4>(tp, n + 1, c1, lin.row_sum[n + 1], lin.bias[n + 1], ys);
                }
                for (; n < N; ++n) {
                    const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                    const int32_t c0[4] = {
                        dot_s8_i8_1x1_sdot(a0, bn, K), dot_s8_i8_1x1_sdot(a1, bn, K),
                        dot_s8_i8_1x1_sdot(a2, bn, K), dot_s8_i8_1x1_sdot(a3, bn, K)
                    };
                    store_quant_col<4>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                }
                m += 4;
            } else if (rem == 3) {
                const int8_t* a0 = base_a + static_cast<size_t>(m) * K;
                const int8_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
                const int8_t* a2 = base_a + static_cast<size_t>(m + 2) * K;
                float* const ys[3] = {
                    y + static_cast<size_t>(m) * N, y + static_cast<size_t>(m + 1) * N,
                    y + static_cast<size_t>(m + 2) * N
                };
                QuantTileParams<3, QuantPolicy> tp(policy, m);
                for (int r = 0; r < 3; ++r) tp.zp[r] -= 128;
                int n = 0;
                for (; n + 2 <= N; n += 2) {
                    int32_t acc[3][2];
                    dot_s8_i8_3x2_sdot(a0, a1, a2, lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K, K, acc);
                    const int32_t c0[3] = {acc[0][0], acc[1][0], acc[2][0]};
                    const int32_t c1[3] = {acc[0][1], acc[1][1], acc[2][1]};
                    store_quant_col<3>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                    store_quant_col<3>(tp, n + 1, c1, lin.row_sum[n + 1], lin.bias[n + 1], ys);
                }
                for (; n < N; ++n) {
                    const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                    const int32_t c0[3] = {
                        dot_s8_i8_1x1_sdot(a0, bn, K), dot_s8_i8_1x1_sdot(a1, bn, K), dot_s8_i8_1x1_sdot(a2, bn, K)
                    };
                    store_quant_col<3>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                }
                m += 3;
            } else if (rem == 2) {
                const int8_t* a0 = base_a + static_cast<size_t>(m) * K;
                const int8_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
                float* const ys[2] = { y + static_cast<size_t>(m) * N, y + static_cast<size_t>(m + 1) * N };
                QuantTileParams<2, QuantPolicy> tp(policy, m);
                for (int r = 0; r < 2; ++r) tp.zp[r] -= 128;
                int n = 0;
                for (; n + 4 <= N; n += 4) {
                    int32_t acc[2][4];
                    dot_s8_i8_2x4_sdot(a0, a1,
                        lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K,
                        lin.w + static_cast<size_t>(n + 2) * K, lin.w + static_cast<size_t>(n + 3) * K, K, acc);
                    for (int c = 0; c < 4; ++c) {
                        const int32_t cc[2] = {acc[0][c], acc[1][c]};
                        store_quant_col<2>(tp, n + c, cc, lin.row_sum[n + c], lin.bias[n + c], ys);
                    }
                }
                for (; n < N; ++n) {
                    const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                    const int32_t c0[2] = {dot_s8_i8_1x1_sdot(a0, bn, K), dot_s8_i8_1x1_sdot(a1, bn, K)};
                    store_quant_col<2>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                }
                m += 2;
            } else {
                const int8_t* a0 = base_a + static_cast<size_t>(m) * K;
                float* const ys[1] = {y + static_cast<size_t>(m) * N};
                QuantTileParams<1, QuantPolicy> tp(policy, m);
                tp.zp[0] -= 128;
                int n = 0;
                for (; n + 4 <= N; n += 4) {
                    int32_t acc[4];
                    dot_s8_i8_1x4_sdot(a0,
                        lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K,
                        lin.w + static_cast<size_t>(n + 2) * K, lin.w + static_cast<size_t>(n + 3) * K, K, acc);
                    for (int c = 0; c < 4; ++c) {
                        const int32_t cc[1] = {acc[c]};
                        store_quant_col<1>(tp, n + c, cc, lin.row_sum[n + c], lin.bias[n + c], ys);
                    }
                }
                for (; n < N; ++n) {
                    const int32_t c0[1] = {dot_s8_i8_1x1_sdot(a0, lin.w + static_cast<size_t>(n) * K, K)};
                    store_quant_col<1>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                }
                m += 1;
            }
        }
        return;
    }
#endif
    const int16_t* base_a = policy.base_a;

    int m = 0;
    while (m < M) {
        const int rem = M - m;
        if (rem == 5 || rem == 9 || rem == 10 || (rem >= 13 && (rem & 3) != 0)) {
            const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
            const int16_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
            const int16_t* a2 = base_a + static_cast<size_t>(m + 2) * K;
            const int16_t* a3 = base_a + static_cast<size_t>(m + 3) * K;
            const int16_t* a4 = base_a + static_cast<size_t>(m + 4) * K;
            float* const ys[5] = {
                y + static_cast<size_t>(m) * N,
                y + static_cast<size_t>(m + 1) * N,
                y + static_cast<size_t>(m + 2) * N,
                y + static_cast<size_t>(m + 3) * N,
                y + static_cast<size_t>(m + 4) * N
            };
            const QuantTileParams<5, QuantPolicy> tp(policy, m);
            int n = 0;
            for (; n + 2 <= N; n += 2) {
                int32_t acc[5][2];
                dot_i16_i8_5x2(a0, a1, a2, a3, a4, lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K, K, acc);
                const int32_t c0[5] = {acc[0][0], acc[1][0], acc[2][0], acc[3][0], acc[4][0]};
                const int32_t c1[5] = {acc[0][1], acc[1][1], acc[2][1], acc[3][1], acc[4][1]};
                store_quant_col<5>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                store_quant_col<5>(tp, n + 1, c1, lin.row_sum[n + 1], lin.bias[n + 1], ys);
            }
            for (; n < N; ++n) {
                const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                const int32_t c0[5] = {
                    dot_i16_i8_1x1(a0, bn, K), dot_i16_i8_1x1(a1, bn, K),
                    dot_i16_i8_1x1(a2, bn, K), dot_i16_i8_1x1(a3, bn, K),
                    dot_i16_i8_1x1(a4, bn, K)
                };
                store_quant_col<5>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
            }
            m += 5;
        } else if (rem >= 4) {
            const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
            const int16_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
            const int16_t* a2 = base_a + static_cast<size_t>(m + 2) * K;
            const int16_t* a3 = base_a + static_cast<size_t>(m + 3) * K;
            float* const ys[4] = {
                y + static_cast<size_t>(m) * N,
                y + static_cast<size_t>(m + 1) * N,
                y + static_cast<size_t>(m + 2) * N,
                y + static_cast<size_t>(m + 3) * N
            };
            const QuantTileParams<4, QuantPolicy> tp(policy, m);
            int n = 0;
            for (; n + 2 <= N; n += 2) {
                int32_t acc[4][2];
                dot_i16_i8_4x2(a0, a1, a2, a3, lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K, K, acc);
                const int32_t c0[4] = {acc[0][0], acc[1][0], acc[2][0], acc[3][0]};
                const int32_t c1[4] = {acc[0][1], acc[1][1], acc[2][1], acc[3][1]};
                store_quant_col<4>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                store_quant_col<4>(tp, n + 1, c1, lin.row_sum[n + 1], lin.bias[n + 1], ys);
            }
            for (; n < N; ++n) {
                const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                const int32_t c0[4] = {
                    dot_i16_i8_1x1(a0, bn, K), dot_i16_i8_1x1(a1, bn, K),
                    dot_i16_i8_1x1(a2, bn, K), dot_i16_i8_1x1(a3, bn, K)
                };
                store_quant_col<4>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
            }
            m += 4;
        } else if (rem == 3) {
            const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
            const int16_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
            const int16_t* a2 = base_a + static_cast<size_t>(m + 2) * K;
            float* const ys[3] = {
                y + static_cast<size_t>(m) * N,
                y + static_cast<size_t>(m + 1) * N,
                y + static_cast<size_t>(m + 2) * N
            };
            const QuantTileParams<3, QuantPolicy> tp(policy, m);
            int n = 0;
            for (; n + 2 <= N; n += 2) {
                int32_t acc[3][2];
                dot_i16_i8_3x2(a0, a1, a2, lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K, K, acc);
                const int32_t c0[3] = {acc[0][0], acc[1][0], acc[2][0]};
                const int32_t c1[3] = {acc[0][1], acc[1][1], acc[2][1]};
                store_quant_col<3>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
                store_quant_col<3>(tp, n + 1, c1, lin.row_sum[n + 1], lin.bias[n + 1], ys);
            }
            for (; n < N; ++n) {
                const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                const int32_t c0[3] = {
                    dot_i16_i8_1x1(a0, bn, K), dot_i16_i8_1x1(a1, bn, K), dot_i16_i8_1x1(a2, bn, K)
                };
                store_quant_col<3>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
            }
            m += 3;
        } else if (rem == 2) {
            const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
            const int16_t* a1 = base_a + static_cast<size_t>(m + 1) * K;
            float* const ys[2] = {
                y + static_cast<size_t>(m) * N,
                y + static_cast<size_t>(m + 1) * N
            };
            const QuantTileParams<2, QuantPolicy> tp(policy, m);
            int n = 0;
            for (; n + 4 <= N; n += 4) {
                int32_t acc[2][4];
                dot_i16_i8_2x4(a0, a1,
                    lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K,
                    lin.w + static_cast<size_t>(n + 2) * K, lin.w + static_cast<size_t>(n + 3) * K, K, acc);
                for (int c = 0; c < 4; ++c) {
                    const int32_t cc[2] = {acc[0][c], acc[1][c]};
                    store_quant_col<2>(tp, n + c, cc, lin.row_sum[n + c], lin.bias[n + c], ys);
                }
            }
            for (; n < N; ++n) {
                const int8_t* bn = lin.w + static_cast<size_t>(n) * K;
                const int32_t c0[2] = {dot_i16_i8_1x1(a0, bn, K), dot_i16_i8_1x1(a1, bn, K)};
                store_quant_col<2>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
            }
            m += 2;
        } else {
            const int16_t* a0 = base_a + static_cast<size_t>(m) * K;
            float* const ys[1] = {y + static_cast<size_t>(m) * N};
            const QuantTileParams<1, QuantPolicy> tp(policy, m);
            int n = 0;
            for (; n + 4 <= N; n += 4) {
                int32_t acc[4];
                dot_i16_i8_1x4(a0,
                    lin.w + static_cast<size_t>(n) * K, lin.w + static_cast<size_t>(n + 1) * K,
                    lin.w + static_cast<size_t>(n + 2) * K, lin.w + static_cast<size_t>(n + 3) * K, K, acc);
                for (int c = 0; c < 4; ++c) {
                    const int32_t cc[1] = {acc[c]};
                    store_quant_col<1>(tp, n + c, cc, lin.row_sum[n + c], lin.bias[n + c], ys);
                }
            }
            for (; n < N; ++n) {
                const int32_t c0[1] = {dot_i16_i8_1x1(a0, lin.w + static_cast<size_t>(n) * K, K)};
                store_quant_col<1>(tp, n, c0, lin.row_sum[n], lin.bias[n], ys);
            }
            m += 1;
        }
    }
}

// Batched matmul [M, K] x [N, K]^T using single-scale pre-quantized tensor [M * K]
inline void linear_mm_quant(const QuantVec& qx, int M, const LinearI8& lin, float* y) {
    linear_mm_quant_impl(UniformQuantPolicy(qx, lin.scale), M, lin, y);
}

#ifdef TLM_COUNT_LINEAR_MM_QUANT_ROWS
inline uint64_t g_linear_mm_quant_rows_calls = 0;
#endif

// Batched matmul [M, K] x [N, K]^T with PER-ROW dynamic quantization (exact single-token parity!)
inline void linear_mm_quant_rows(const QuantRows& qr, const LinearI8& lin, float* y) {
#ifdef TLM_COUNT_LINEAR_MM_QUANT_ROWS
    ++g_linear_mm_quant_rows_calls;
#endif
    linear_mm_quant_impl(PerRowQuantPolicy(qr, lin.scale), qr.M, lin, y);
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

// ============================================================================
// Block-quantized Q8_0 x Q8_0 and Q4_0 x Q8_0 dot-product & multi-row tiled GEMV/GEMM kernels
// (ARMv8.2 SDOT __ARM_FEATURE_DOTPROD / runtime HWCAP_ASIMDDP, ARMv8.0 NEON fallback, AVX2, scalar)
// ============================================================================
#if defined(TLM_USE_NEON) && (defined(__ARM_FEATURE_DOTPROD) || defined(TLM_NEON_RUNTIME_DOTPROD))
#if defined(TLM_NEON_RUNTIME_DOTPROD)
#define TLM_BLK_SDOT_ATTR TLM_DOTPROD_ATTR
#else
#define TLM_BLK_SDOT_ATTR
#endif

inline TLM_BLK_SDOT_ATTR int32_t blk_dot_q8_q8_sdot(const int8_t* a, const int8_t* b) noexcept {
    int32x4_t acc = vdupq_n_s32(0);
    acc = vdotq_s32(acc, vld1q_s8(a), vld1q_s8(b));
    acc = vdotq_s32(acc, vld1q_s8(a + 16), vld1q_s8(b + 16));
    return hsum_s32_neon(acc);
}

inline TLM_BLK_SDOT_ATTR int32_t blk_dot_q4_q8_sdot(const int8_t* a, const uint8_t* q4) noexcept {
    const uint8x16_t vmask = vdupq_n_u8(0x0Fu);
    const int8x16_t v8 = vdupq_n_s8(8);
    const uint8x16_t packed = vld1q_u8(q4);
    const int8x16_t lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(packed, vmask)), v8);
    const int8x16_t hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(packed, 4)), v8);
    int32x4_t acc = vdupq_n_s32(0);
    acc = vdotq_s32(acc, vld1q_s8(a), lo);
    acc = vdotq_s32(acc, vld1q_s8(a + 16), hi);
    return hsum_s32_neon(acc);
}

inline TLM_BLK_SDOT_ATTR float dot_q8_0_q8_0_1x1_sdot(const BlockQ8_0* a, const BlockQ8_0* b, int nb) noexcept {
    float sum = 0.0f;
    for (int i = 0; i < nb; ++i) {
        sum += static_cast<float>(blk_dot_q8_q8_sdot(a[i].qs, b[i].qs)) * (fp16_to_f32(a[i].d) * fp16_to_f32(b[i].d));
    }
    return sum;
}

inline TLM_BLK_SDOT_ATTR void dot_q8_0_q8_0_1x4_sdot(
    const BlockQ8_0* a,
    const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3,
    int nb, float out[4]) noexcept
{
    float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f;
    for (int i = 0; i < nb; ++i) {
        const float da = fp16_to_f32(a[i].d);
        const int8x16_t a0 = vld1q_s8(a[i].qs);
        const int8x16_t a1 = vld1q_s8(a[i].qs + 16);
        int32x4_t c0 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), a0, vld1q_s8(b0[i].qs)), a1, vld1q_s8(b0[i].qs + 16));
        int32x4_t c1 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), a0, vld1q_s8(b1[i].qs)), a1, vld1q_s8(b1[i].qs + 16));
        int32x4_t c2 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), a0, vld1q_s8(b2[i].qs)), a1, vld1q_s8(b2[i].qs + 16));
        int32x4_t c3 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), a0, vld1q_s8(b3[i].qs)), a1, vld1q_s8(b3[i].qs + 16));
        s0 += static_cast<float>(hsum_s32_neon(c0)) * (da * fp16_to_f32(b0[i].d));
        s1 += static_cast<float>(hsum_s32_neon(c1)) * (da * fp16_to_f32(b1[i].d));
        s2 += static_cast<float>(hsum_s32_neon(c2)) * (da * fp16_to_f32(b2[i].d));
        s3 += static_cast<float>(hsum_s32_neon(c3)) * (da * fp16_to_f32(b3[i].d));
    }
    out[0] = s0; out[1] = s1; out[2] = s2; out[3] = s3;
}

inline TLM_BLK_SDOT_ATTR void dot_q8_0_q8_0_2x4_sdot(
    const BlockQ8_0* a0, const BlockQ8_0* a1,
    const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3,
    int nb, float out[2][4]) noexcept
{
    float s[2][4] = {{0}};
    const BlockQ8_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da0 = fp16_to_f32(a0[i].d), da1 = fp16_to_f32(a1[i].d);
        const int8x16_t va0l = vld1q_s8(a0[i].qs), va0h = vld1q_s8(a0[i].qs + 16);
        const int8x16_t va1l = vld1q_s8(a1[i].qs), va1h = vld1q_s8(a1[i].qs + 16);
        for (int c = 0; c < 4; ++c) {
            const int8x16_t vbl = vld1q_s8(bs[c][i].qs), vbh = vld1q_s8(bs[c][i].qs + 16);
            const float db = fp16_to_f32(bs[c][i].d);
            int32x4_t c0 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), va0l, vbl), va0h, vbh);
            int32x4_t c1 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), va1l, vbl), va1h, vbh);
            s[0][c] += static_cast<float>(hsum_s32_neon(c0)) * (da0 * db);
            s[1][c] += static_cast<float>(hsum_s32_neon(c1)) * (da1 * db);
        }
    }
    for (int r = 0; r < 2; ++r) for (int c = 0; c < 4; ++c) out[r][c] = s[r][c];
}

inline TLM_BLK_SDOT_ATTR void dot_q8_0_q8_0_4x2_sdot(
    const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3,
    const BlockQ8_0* b0, const BlockQ8_0* b1,
    int nb, float out[4][2]) noexcept
{
    float s[4][2] = {{0}};
    const BlockQ8_0* as[4] = {a0, a1, a2, a3};
    for (int i = 0; i < nb; ++i) {
        const int8x16_t vb0l = vld1q_s8(b0[i].qs), vb0h = vld1q_s8(b0[i].qs + 16);
        const int8x16_t vb1l = vld1q_s8(b1[i].qs), vb1h = vld1q_s8(b1[i].qs + 16);
        const float db0 = fp16_to_f32(b0[i].d), db1 = fp16_to_f32(b1[i].d);
        for (int r = 0; r < 4; ++r) {
            const float da = fp16_to_f32(as[r][i].d);
            const int8x16_t val = vld1q_s8(as[r][i].qs), vah = vld1q_s8(as[r][i].qs + 16);
            int32x4_t c0 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), val, vb0l), vah, vb0h);
            int32x4_t c1 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), val, vb1l), vah, vb1h);
            s[r][0] += static_cast<float>(hsum_s32_neon(c0)) * (da * db0);
            s[r][1] += static_cast<float>(hsum_s32_neon(c1)) * (da * db1);
        }
    }
    for (int r = 0; r < 4; ++r) { out[r][0] = s[r][0]; out[r][1] = s[r][1]; }
}

inline TLM_BLK_SDOT_ATTR float dot_q4_0_q8_0_1x1_sdot(const BlockQ8_0* a, const BlockQ4_0* b, int nb) noexcept {
    float sum = 0.0f;
    for (int i = 0; i < nb; ++i) {
        sum += static_cast<float>(blk_dot_q4_q8_sdot(a[i].qs, b[i].qs)) * (fp16_to_f32(a[i].d) * fp16_to_f32(b[i].d));
    }
    return sum;
}

inline TLM_BLK_SDOT_ATTR void dot_q4_0_q8_0_1x4_sdot(
    const BlockQ8_0* a,
    const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3,
    int nb, float out[4]) noexcept
{
    const uint8x16_t vmask = vdupq_n_u8(0x0Fu);
    const int8x16_t v8 = vdupq_n_s8(8);
    float s[4] = {0, 0, 0, 0};
    const BlockQ4_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da = fp16_to_f32(a[i].d);
        const int8x16_t al = vld1q_s8(a[i].qs), ah = vld1q_s8(a[i].qs + 16);
        for (int c = 0; c < 4; ++c) {
            const uint8x16_t p = vld1q_u8(bs[c][i].qs);
            const int8x16_t lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p, vmask)), v8);
            const int8x16_t hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p, 4)), v8);
            int32x4_t acc = vdotq_s32(vdotq_s32(vdupq_n_s32(0), al, lo), ah, hi);
            s[c] += static_cast<float>(hsum_s32_neon(acc)) * (da * fp16_to_f32(bs[c][i].d));
        }
    }
    for (int c = 0; c < 4; ++c) out[c] = s[c];
}

inline TLM_BLK_SDOT_ATTR void dot_q4_0_q8_0_2x4_sdot(
    const BlockQ8_0* a0, const BlockQ8_0* a1,
    const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3,
    int nb, float out[2][4]) noexcept
{
    const uint8x16_t vmask = vdupq_n_u8(0x0Fu);
    const int8x16_t v8 = vdupq_n_s8(8);
    float s[2][4] = {{0}};
    const BlockQ4_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da0 = fp16_to_f32(a0[i].d), da1 = fp16_to_f32(a1[i].d);
        const int8x16_t a0l = vld1q_s8(a0[i].qs), a0h = vld1q_s8(a0[i].qs + 16);
        const int8x16_t a1l = vld1q_s8(a1[i].qs), a1h = vld1q_s8(a1[i].qs + 16);
        for (int c = 0; c < 4; ++c) {
            const uint8x16_t p = vld1q_u8(bs[c][i].qs);
            const int8x16_t lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p, vmask)), v8);
            const int8x16_t hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p, 4)), v8);
            const float db = fp16_to_f32(bs[c][i].d);
            int32x4_t c0 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), a0l, lo), a0h, hi);
            int32x4_t c1 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), a1l, lo), a1h, hi);
            s[0][c] += static_cast<float>(hsum_s32_neon(c0)) * (da0 * db);
            s[1][c] += static_cast<float>(hsum_s32_neon(c1)) * (da1 * db);
        }
    }
    for (int r = 0; r < 2; ++r) for (int c = 0; c < 4; ++c) out[r][c] = s[r][c];
}

inline TLM_BLK_SDOT_ATTR void dot_q4_0_q8_0_4x2_sdot(
    const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3,
    const BlockQ4_0* b0, const BlockQ4_0* b1,
    int nb, float out[4][2]) noexcept
{
    const uint8x16_t vmask = vdupq_n_u8(0x0Fu);
    const int8x16_t v8 = vdupq_n_s8(8);
    float s[4][2] = {{0}};
    const BlockQ8_0* as[4] = {a0, a1, a2, a3};
    for (int i = 0; i < nb; ++i) {
        const uint8x16_t p0 = vld1q_u8(b0[i].qs), p1 = vld1q_u8(b1[i].qs);
        const int8x16_t b0l = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p0, vmask)), v8);
        const int8x16_t b0h = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p0, 4)), v8);
        const int8x16_t b1l = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p1, vmask)), v8);
        const int8x16_t b1h = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p1, 4)), v8);
        const float db0 = fp16_to_f32(b0[i].d), db1 = fp16_to_f32(b1[i].d);
        for (int r = 0; r < 4; ++r) {
            const float da = fp16_to_f32(as[r][i].d);
            const int8x16_t val = vld1q_s8(as[r][i].qs), vah = vld1q_s8(as[r][i].qs + 16);
            int32x4_t c0 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), val, b0l), vah, b0h);
            int32x4_t c1 = vdotq_s32(vdotq_s32(vdupq_n_s32(0), val, b1l), vah, b1h);
            s[r][0] += static_cast<float>(hsum_s32_neon(c0)) * (da * db0);
            s[r][1] += static_cast<float>(hsum_s32_neon(c1)) * (da * db1);
        }
    }
    for (int r = 0; r < 4; ++r) { out[r][0] = s[r][0]; out[r][1] = s[r][1]; }
}
#undef TLM_BLK_SDOT_ATTR
#endif // TLM_USE_NEON && (__ARM_FEATURE_DOTPROD || TLM_NEON_RUNTIME_DOTPROD)

#if defined(TLM_USE_NEON) && !defined(__ARM_FEATURE_DOTPROD)
inline int32_t blk_dot_s8x32_neon(int8x16_t a0, int8x16_t a1, int8x16_t b0, int8x16_t b1) noexcept {
    int16x8_t p0 = vmull_s8(vget_low_s8(a0), vget_low_s8(b0));
    int16x8_t p1 = vmull_s8(vget_high_s8(a0), vget_high_s8(b0));
    int16x8_t p2 = vmull_s8(vget_low_s8(a1), vget_low_s8(b1));
    int16x8_t p3 = vmull_s8(vget_high_s8(a1), vget_high_s8(b1));
    int32x4_t s = vpaddlq_s16(p0);
    s = vpadalq_s16(s, p1);
    s = vpadalq_s16(s, p2);
    s = vpadalq_s16(s, p3);
    return hsum_s32_neon(s);
}

inline float dot_q8_0_q8_0_1x1_neon(const BlockQ8_0* a, const BlockQ8_0* b, int nb) noexcept {
    float sum = 0.0f;
    for (int i = 0; i < nb; ++i) {
        int32_t d = blk_dot_s8x32_neon(
            vld1q_s8(a[i].qs), vld1q_s8(a[i].qs + 16),
            vld1q_s8(b[i].qs), vld1q_s8(b[i].qs + 16));
        sum += static_cast<float>(d) * (fp16_to_f32(a[i].d) * fp16_to_f32(b[i].d));
    }
    return sum;
}

inline void dot_q8_0_q8_0_1x4_neon(
    const BlockQ8_0* a,
    const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3,
    int nb, float out[4]) noexcept
{
    float s[4] = {0, 0, 0, 0};
    const BlockQ8_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da = fp16_to_f32(a[i].d);
        const int8x16_t al = vld1q_s8(a[i].qs), ah = vld1q_s8(a[i].qs + 16);
        for (int c = 0; c < 4; ++c) {
            int32_t d = blk_dot_s8x32_neon(al, ah, vld1q_s8(bs[c][i].qs), vld1q_s8(bs[c][i].qs + 16));
            s[c] += static_cast<float>(d) * (da * fp16_to_f32(bs[c][i].d));
        }
    }
    for (int c = 0; c < 4; ++c) out[c] = s[c];
}

inline void dot_q8_0_q8_0_2x4_neon(
    const BlockQ8_0* a0, const BlockQ8_0* a1,
    const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3,
    int nb, float out[2][4]) noexcept
{
    float s[2][4] = {{0}};
    const BlockQ8_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da0 = fp16_to_f32(a0[i].d), da1 = fp16_to_f32(a1[i].d);
        const int8x16_t a0l = vld1q_s8(a0[i].qs), a0h = vld1q_s8(a0[i].qs + 16);
        const int8x16_t a1l = vld1q_s8(a1[i].qs), a1h = vld1q_s8(a1[i].qs + 16);
        for (int c = 0; c < 4; ++c) {
            const int8x16_t bl = vld1q_s8(bs[c][i].qs), bh = vld1q_s8(bs[c][i].qs + 16);
            const float db = fp16_to_f32(bs[c][i].d);
            s[0][c] += static_cast<float>(blk_dot_s8x32_neon(a0l, a0h, bl, bh)) * (da0 * db);
            s[1][c] += static_cast<float>(blk_dot_s8x32_neon(a1l, a1h, bl, bh)) * (da1 * db);
        }
    }
    for (int r = 0; r < 2; ++r) for (int c = 0; c < 4; ++c) out[r][c] = s[r][c];
}

inline void dot_q8_0_q8_0_4x2_neon(
    const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3,
    const BlockQ8_0* b0, const BlockQ8_0* b1,
    int nb, float out[4][2]) noexcept
{
    float s[4][2] = {{0}};
    const BlockQ8_0* as[4] = {a0, a1, a2, a3};
    for (int i = 0; i < nb; ++i) {
        const int8x16_t b0l = vld1q_s8(b0[i].qs), b0h = vld1q_s8(b0[i].qs + 16);
        const int8x16_t b1l = vld1q_s8(b1[i].qs), b1h = vld1q_s8(b1[i].qs + 16);
        const float db0 = fp16_to_f32(b0[i].d), db1 = fp16_to_f32(b1[i].d);
        for (int r = 0; r < 4; ++r) {
            const float da = fp16_to_f32(as[r][i].d);
            const int8x16_t al = vld1q_s8(as[r][i].qs), ah = vld1q_s8(as[r][i].qs + 16);
            s[r][0] += static_cast<float>(blk_dot_s8x32_neon(al, ah, b0l, b0h)) * (da * db0);
            s[r][1] += static_cast<float>(blk_dot_s8x32_neon(al, ah, b1l, b1h)) * (da * db1);
        }
    }
    for (int r = 0; r < 4; ++r) { out[r][0] = s[r][0]; out[r][1] = s[r][1]; }
}

inline float dot_q4_0_q8_0_1x1_neon(const BlockQ8_0* a, const BlockQ4_0* b, int nb) noexcept {
    const uint8x16_t vmask = vdupq_n_u8(0x0Fu);
    const int8x16_t v8 = vdupq_n_s8(8);
    float sum = 0.0f;
    for (int i = 0; i < nb; ++i) {
        const uint8x16_t p = vld1q_u8(b[i].qs);
        const int8x16_t lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p, vmask)), v8);
        const int8x16_t hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p, 4)), v8);
        int32_t d = blk_dot_s8x32_neon(vld1q_s8(a[i].qs), vld1q_s8(a[i].qs + 16), lo, hi);
        sum += static_cast<float>(d) * (fp16_to_f32(a[i].d) * fp16_to_f32(b[i].d));
    }
    return sum;
}

inline void dot_q4_0_q8_0_1x4_neon(
    const BlockQ8_0* a,
    const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3,
    int nb, float out[4]) noexcept
{
    const uint8x16_t vmask = vdupq_n_u8(0x0Fu);
    const int8x16_t v8 = vdupq_n_s8(8);
    float s[4] = {0, 0, 0, 0};
    const BlockQ4_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da = fp16_to_f32(a[i].d);
        const int8x16_t al = vld1q_s8(a[i].qs), ah = vld1q_s8(a[i].qs + 16);
        for (int c = 0; c < 4; ++c) {
            const uint8x16_t p = vld1q_u8(bs[c][i].qs);
            const int8x16_t lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p, vmask)), v8);
            const int8x16_t hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p, 4)), v8);
            s[c] += static_cast<float>(blk_dot_s8x32_neon(al, ah, lo, hi)) * (da * fp16_to_f32(bs[c][i].d));
        }
    }
    for (int c = 0; c < 4; ++c) out[c] = s[c];
}

inline void dot_q4_0_q8_0_2x4_neon(
    const BlockQ8_0* a0, const BlockQ8_0* a1,
    const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3,
    int nb, float out[2][4]) noexcept
{
    const uint8x16_t vmask = vdupq_n_u8(0x0Fu);
    const int8x16_t v8 = vdupq_n_s8(8);
    float s[2][4] = {{0}};
    const BlockQ4_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da0 = fp16_to_f32(a0[i].d), da1 = fp16_to_f32(a1[i].d);
        const int8x16_t a0l = vld1q_s8(a0[i].qs), a0h = vld1q_s8(a0[i].qs + 16);
        const int8x16_t a1l = vld1q_s8(a1[i].qs), a1h = vld1q_s8(a1[i].qs + 16);
        for (int c = 0; c < 4; ++c) {
            const uint8x16_t p = vld1q_u8(bs[c][i].qs);
            const int8x16_t lo = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p, vmask)), v8);
            const int8x16_t hi = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p, 4)), v8);
            const float db = fp16_to_f32(bs[c][i].d);
            s[0][c] += static_cast<float>(blk_dot_s8x32_neon(a0l, a0h, lo, hi)) * (da0 * db);
            s[1][c] += static_cast<float>(blk_dot_s8x32_neon(a1l, a1h, lo, hi)) * (da1 * db);
        }
    }
    for (int r = 0; r < 2; ++r) for (int c = 0; c < 4; ++c) out[r][c] = s[r][c];
}

inline void dot_q4_0_q8_0_4x2_neon(
    const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3,
    const BlockQ4_0* b0, const BlockQ4_0* b1,
    int nb, float out[4][2]) noexcept
{
    const uint8x16_t vmask = vdupq_n_u8(0x0Fu);
    const int8x16_t v8 = vdupq_n_s8(8);
    float s[4][2] = {{0}};
    const BlockQ8_0* as[4] = {a0, a1, a2, a3};
    for (int i = 0; i < nb; ++i) {
        const uint8x16_t p0 = vld1q_u8(b0[i].qs), p1 = vld1q_u8(b1[i].qs);
        const int8x16_t b0l = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p0, vmask)), v8);
        const int8x16_t b0h = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p0, 4)), v8);
        const int8x16_t b1l = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(p1, vmask)), v8);
        const int8x16_t b1h = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(p1, 4)), v8);
        const float db0 = fp16_to_f32(b0[i].d), db1 = fp16_to_f32(b1[i].d);
        for (int r = 0; r < 4; ++r) {
            const float da = fp16_to_f32(as[r][i].d);
            const int8x16_t al = vld1q_s8(as[r][i].qs), ah = vld1q_s8(as[r][i].qs + 16);
            s[r][0] += static_cast<float>(blk_dot_s8x32_neon(al, ah, b0l, b0h)) * (da * db0);
            s[r][1] += static_cast<float>(blk_dot_s8x32_neon(al, ah, b1l, b1h)) * (da * db1);
        }
    }
    for (int r = 0; r < 4; ++r) { out[r][0] = s[r][0]; out[r][1] = s[r][1]; }
}
#endif // TLM_USE_NEON && !__ARM_FEATURE_DOTPROD

#if defined(TLM_USE_NEON)
inline float dot_q8_0_q8_0_1x1(const BlockQ8_0* a, const BlockQ8_0* b, int nb) noexcept {
#if defined(__ARM_FEATURE_DOTPROD)
    return dot_q8_0_q8_0_1x1_sdot(a, b, nb);
#elif defined(TLM_NEON_RUNTIME_DOTPROD)
    return neon_has_dotprod() ? dot_q8_0_q8_0_1x1_sdot(a, b, nb) : dot_q8_0_q8_0_1x1_neon(a, b, nb);
#else
    return dot_q8_0_q8_0_1x1_neon(a, b, nb);
#endif
}
inline void dot_q8_0_q8_0_1x4(const BlockQ8_0* a, const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3, int nb, float out[4]) noexcept {
#if defined(__ARM_FEATURE_DOTPROD)
    dot_q8_0_q8_0_1x4_sdot(a, b0, b1, b2, b3, nb, out);
#elif defined(TLM_NEON_RUNTIME_DOTPROD)
    if (neon_has_dotprod()) dot_q8_0_q8_0_1x4_sdot(a, b0, b1, b2, b3, nb, out);
    else dot_q8_0_q8_0_1x4_neon(a, b0, b1, b2, b3, nb, out);
#else
    dot_q8_0_q8_0_1x4_neon(a, b0, b1, b2, b3, nb, out);
#endif
}
inline void dot_q8_0_q8_0_2x4(const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3, int nb, float out[2][4]) noexcept {
#if defined(__ARM_FEATURE_DOTPROD)
    dot_q8_0_q8_0_2x4_sdot(a0, a1, b0, b1, b2, b3, nb, out);
#elif defined(TLM_NEON_RUNTIME_DOTPROD)
    if (neon_has_dotprod()) dot_q8_0_q8_0_2x4_sdot(a0, a1, b0, b1, b2, b3, nb, out);
    else dot_q8_0_q8_0_2x4_neon(a0, a1, b0, b1, b2, b3, nb, out);
#else
    dot_q8_0_q8_0_2x4_neon(a0, a1, b0, b1, b2, b3, nb, out);
#endif
}
inline void dot_q8_0_q8_0_4x2(const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3, const BlockQ8_0* b0, const BlockQ8_0* b1, int nb, float out[4][2]) noexcept {
#if defined(__ARM_FEATURE_DOTPROD)
    dot_q8_0_q8_0_4x2_sdot(a0, a1, a2, a3, b0, b1, nb, out);
#elif defined(TLM_NEON_RUNTIME_DOTPROD)
    if (neon_has_dotprod()) dot_q8_0_q8_0_4x2_sdot(a0, a1, a2, a3, b0, b1, nb, out);
    else dot_q8_0_q8_0_4x2_neon(a0, a1, a2, a3, b0, b1, nb, out);
#else
    dot_q8_0_q8_0_4x2_neon(a0, a1, a2, a3, b0, b1, nb, out);
#endif
}
inline float dot_q4_0_q8_0_1x1(const BlockQ8_0* a, const BlockQ4_0* b, int nb) noexcept {
#if defined(__ARM_FEATURE_DOTPROD)
    return dot_q4_0_q8_0_1x1_sdot(a, b, nb);
#elif defined(TLM_NEON_RUNTIME_DOTPROD)
    return neon_has_dotprod() ? dot_q4_0_q8_0_1x1_sdot(a, b, nb) : dot_q4_0_q8_0_1x1_neon(a, b, nb);
#else
    return dot_q4_0_q8_0_1x1_neon(a, b, nb);
#endif
}
inline void dot_q4_0_q8_0_1x4(const BlockQ8_0* a, const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3, int nb, float out[4]) noexcept {
#if defined(__ARM_FEATURE_DOTPROD)
    dot_q4_0_q8_0_1x4_sdot(a, b0, b1, b2, b3, nb, out);
#elif defined(TLM_NEON_RUNTIME_DOTPROD)
    if (neon_has_dotprod()) dot_q4_0_q8_0_1x4_sdot(a, b0, b1, b2, b3, nb, out);
    else dot_q4_0_q8_0_1x4_neon(a, b0, b1, b2, b3, nb, out);
#else
    dot_q4_0_q8_0_1x4_neon(a, b0, b1, b2, b3, nb, out);
#endif
}
inline void dot_q4_0_q8_0_2x4(const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3, int nb, float out[2][4]) noexcept {
#if defined(__ARM_FEATURE_DOTPROD)
    dot_q4_0_q8_0_2x4_sdot(a0, a1, b0, b1, b2, b3, nb, out);
#elif defined(TLM_NEON_RUNTIME_DOTPROD)
    if (neon_has_dotprod()) dot_q4_0_q8_0_2x4_sdot(a0, a1, b0, b1, b2, b3, nb, out);
    else dot_q4_0_q8_0_2x4_neon(a0, a1, b0, b1, b2, b3, nb, out);
#else
    dot_q4_0_q8_0_2x4_neon(a0, a1, b0, b1, b2, b3, nb, out);
#endif
}
inline void dot_q4_0_q8_0_4x2(const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3, const BlockQ4_0* b0, const BlockQ4_0* b1, int nb, float out[4][2]) noexcept {
#if defined(__ARM_FEATURE_DOTPROD)
    dot_q4_0_q8_0_4x2_sdot(a0, a1, a2, a3, b0, b1, nb, out);
#elif defined(TLM_NEON_RUNTIME_DOTPROD)
    if (neon_has_dotprod()) dot_q4_0_q8_0_4x2_sdot(a0, a1, a2, a3, b0, b1, nb, out);
    else dot_q4_0_q8_0_4x2_neon(a0, a1, a2, a3, b0, b1, nb, out);
#else
    dot_q4_0_q8_0_4x2_neon(a0, a1, a2, a3, b0, b1, nb, out);
#endif
}
#elif defined(TLM_USE_AVX2) || defined(TLM_USE_AVX512)
inline int32_t blk_dot_s8x32_avx2(__m256i va, __m256i vb) noexcept {
    // Exact signed int8 x int8 dot product: abs(va) * sign(vb, va) -> maddubs_epi16 -> madd_epi16
    // Note: quantize_row_q8_0 clamps to [-127..127]; for arbitrary int8 including -128 we widen to i16 safely.
    __m256i al = _mm256_cvtepi8_epi16(_mm256_castsi256_si128(va));
    __m256i ah = _mm256_cvtepi8_epi16(_mm256_extracti128_si256(va, 1));
    __m256i bl = _mm256_cvtepi8_epi16(_mm256_castsi256_si128(vb));
    __m256i bh = _mm256_cvtepi8_epi16(_mm256_extracti128_si256(vb, 1));
    __m256i acc = _mm256_add_epi32(_mm256_madd_epi16(al, bl), _mm256_madd_epi16(ah, bh));
    return hsum_epi32_256(acc);
}

inline __m256i unpack_q4_0_avx2(const uint8_t* qs) noexcept {
    const __m128i p = _mm_loadu_si128(reinterpret_cast<const __m128i*>(qs));
    const __m128i mask = _mm_set1_epi8(0x0F);
    const __m128i lo = _mm_and_si128(p, mask);
    const __m128i hi = _mm_and_si128(_mm_srli_epi16(p, 4), mask);
    const __m256i u = _mm256_inserti128_si256(_mm256_castsi128_si256(lo), hi, 1);
    return _mm256_sub_epi8(u, _mm256_set1_epi8(8));
}

inline float dot_q8_0_q8_0_1x1(const BlockQ8_0* a, const BlockQ8_0* b, int nb) noexcept {
    float sum = 0.0f;
    for (int i = 0; i < nb; ++i) {
        __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a[i].qs));
        __m256i vb = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(b[i].qs));
        sum += static_cast<float>(blk_dot_s8x32_avx2(va, vb)) * (fp16_to_f32(a[i].d) * fp16_to_f32(b[i].d));
    }
    return sum;
}

inline void dot_q8_0_q8_0_1x4(
    const BlockQ8_0* a,
    const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3,
    int nb, float out[4]) noexcept
{
    float s[4] = {0, 0, 0, 0};
    const BlockQ8_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da = fp16_to_f32(a[i].d);
        __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a[i].qs));
        for (int c = 0; c < 4; ++c) {
            __m256i vb = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(bs[c][i].qs));
            s[c] += static_cast<float>(blk_dot_s8x32_avx2(va, vb)) * (da * fp16_to_f32(bs[c][i].d));
        }
    }
    for (int c = 0; c < 4; ++c) out[c] = s[c];
}

inline void dot_q8_0_q8_0_2x4(
    const BlockQ8_0* a0, const BlockQ8_0* a1,
    const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3,
    int nb, float out[2][4]) noexcept
{
    float s[2][4] = {{0}};
    const BlockQ8_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da0 = fp16_to_f32(a0[i].d), da1 = fp16_to_f32(a1[i].d);
        __m256i va0 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a0[i].qs));
        __m256i va1 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a1[i].qs));
        for (int c = 0; c < 4; ++c) {
            __m256i vb = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(bs[c][i].qs));
            const float db = fp16_to_f32(bs[c][i].d);
            s[0][c] += static_cast<float>(blk_dot_s8x32_avx2(va0, vb)) * (da0 * db);
            s[1][c] += static_cast<float>(blk_dot_s8x32_avx2(va1, vb)) * (da1 * db);
        }
    }
    for (int r = 0; r < 2; ++r) for (int c = 0; c < 4; ++c) out[r][c] = s[r][c];
}

inline void dot_q8_0_q8_0_4x2(
    const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3,
    const BlockQ8_0* b0, const BlockQ8_0* b1,
    int nb, float out[4][2]) noexcept
{
    float s[4][2] = {{0}};
    const BlockQ8_0* as[4] = {a0, a1, a2, a3};
    for (int i = 0; i < nb; ++i) {
        __m256i vb0 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(b0[i].qs));
        __m256i vb1 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(b1[i].qs));
        const float db0 = fp16_to_f32(b0[i].d), db1 = fp16_to_f32(b1[i].d);
        for (int r = 0; r < 4; ++r) {
            const float da = fp16_to_f32(as[r][i].d);
            __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(as[r][i].qs));
            s[r][0] += static_cast<float>(blk_dot_s8x32_avx2(va, vb0)) * (da * db0);
            s[r][1] += static_cast<float>(blk_dot_s8x32_avx2(va, vb1)) * (da * db1);
        }
    }
    for (int r = 0; r < 4; ++r) { out[r][0] = s[r][0]; out[r][1] = s[r][1]; }
}

inline float dot_q4_0_q8_0_1x1(const BlockQ8_0* a, const BlockQ4_0* b, int nb) noexcept {
    float sum = 0.0f;
    for (int i = 0; i < nb; ++i) {
        __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a[i].qs));
        __m256i vb = unpack_q4_0_avx2(b[i].qs);
        sum += static_cast<float>(blk_dot_s8x32_avx2(va, vb)) * (fp16_to_f32(a[i].d) * fp16_to_f32(b[i].d));
    }
    return sum;
}

inline void dot_q4_0_q8_0_1x4(
    const BlockQ8_0* a,
    const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3,
    int nb, float out[4]) noexcept
{
    float s[4] = {0, 0, 0, 0};
    const BlockQ4_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da = fp16_to_f32(a[i].d);
        __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a[i].qs));
        for (int c = 0; c < 4; ++c) {
            __m256i vb = unpack_q4_0_avx2(bs[c][i].qs);
            s[c] += static_cast<float>(blk_dot_s8x32_avx2(va, vb)) * (da * fp16_to_f32(bs[c][i].d));
        }
    }
    for (int c = 0; c < 4; ++c) out[c] = s[c];
}

inline void dot_q4_0_q8_0_2x4(
    const BlockQ8_0* a0, const BlockQ8_0* a1,
    const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3,
    int nb, float out[2][4]) noexcept
{
    float s[2][4] = {{0}};
    const BlockQ4_0* bs[4] = {b0, b1, b2, b3};
    for (int i = 0; i < nb; ++i) {
        const float da0 = fp16_to_f32(a0[i].d), da1 = fp16_to_f32(a1[i].d);
        __m256i va0 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a0[i].qs));
        __m256i va1 = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(a1[i].qs));
        for (int c = 0; c < 4; ++c) {
            __m256i vb = unpack_q4_0_avx2(bs[c][i].qs);
            const float db = fp16_to_f32(bs[c][i].d);
            s[0][c] += static_cast<float>(blk_dot_s8x32_avx2(va0, vb)) * (da0 * db);
            s[1][c] += static_cast<float>(blk_dot_s8x32_avx2(va1, vb)) * (da1 * db);
        }
    }
    for (int r = 0; r < 2; ++r) for (int c = 0; c < 4; ++c) out[r][c] = s[r][c];
}

inline void dot_q4_0_q8_0_4x2(
    const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3,
    const BlockQ4_0* b0, const BlockQ4_0* b1,
    int nb, float out[4][2]) noexcept
{
    float s[4][2] = {{0}};
    const BlockQ8_0* as[4] = {a0, a1, a2, a3};
    for (int i = 0; i < nb; ++i) {
        __m256i vb0 = unpack_q4_0_avx2(b0[i].qs);
        __m256i vb1 = unpack_q4_0_avx2(b1[i].qs);
        const float db0 = fp16_to_f32(b0[i].d), db1 = fp16_to_f32(b1[i].d);
        for (int r = 0; r < 4; ++r) {
            const float da = fp16_to_f32(as[r][i].d);
            __m256i va = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(as[r][i].qs));
            s[r][0] += static_cast<float>(blk_dot_s8x32_avx2(va, vb0)) * (da * db0);
            s[r][1] += static_cast<float>(blk_dot_s8x32_avx2(va, vb1)) * (da * db1);
        }
    }
    for (int r = 0; r < 4; ++r) { out[r][0] = s[r][0]; out[r][1] = s[r][1]; }
}
#else
inline float dot_q8_0_q8_0_1x1(const BlockQ8_0* a, const BlockQ8_0* b, int nb) noexcept {
    float sum = 0.0f;
    for (int i = 0; i < nb; ++i) {
        int32_t s = 0;
        for (int j = 0; j < QK_BLOCK; ++j) s += static_cast<int32_t>(a[i].qs[j]) * static_cast<int32_t>(b[i].qs[j]);
        sum += static_cast<float>(s) * (fp16_to_f32(a[i].d) * fp16_to_f32(b[i].d));
    }
    return sum;
}
inline void dot_q8_0_q8_0_1x4(const BlockQ8_0* a, const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3, int nb, float out[4]) noexcept {
    out[0] = dot_q8_0_q8_0_1x1(a, b0, nb); out[1] = dot_q8_0_q8_0_1x1(a, b1, nb);
    out[2] = dot_q8_0_q8_0_1x1(a, b2, nb); out[3] = dot_q8_0_q8_0_1x1(a, b3, nb);
}
inline void dot_q8_0_q8_0_2x4(const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* b0, const BlockQ8_0* b1, const BlockQ8_0* b2, const BlockQ8_0* b3, int nb, float out[2][4]) noexcept {
    dot_q8_0_q8_0_1x4(a0, b0, b1, b2, b3, nb, out[0]);
    dot_q8_0_q8_0_1x4(a1, b0, b1, b2, b3, nb, out[1]);
}
inline void dot_q8_0_q8_0_4x2(const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3, const BlockQ8_0* b0, const BlockQ8_0* b1, int nb, float out[4][2]) noexcept {
    const BlockQ8_0* as[4] = {a0, a1, a2, a3};
    for (int r = 0; r < 4; ++r) {
        out[r][0] = dot_q8_0_q8_0_1x1(as[r], b0, nb);
        out[r][1] = dot_q8_0_q8_0_1x1(as[r], b1, nb);
    }
}
inline float dot_q4_0_q8_0_1x1(const BlockQ8_0* a, const BlockQ4_0* b, int nb) noexcept {
    float sum = 0.0f;
    for (int i = 0; i < nb; ++i) {
        int32_t s = 0;
        for (int j = 0; j < 16; ++j) {
            int32_t v0 = static_cast<int32_t>(b[i].qs[j] & 0x0Fu) - 8;
            int32_t v1 = static_cast<int32_t>(b[i].qs[j] >> 4) - 8;
            s += static_cast<int32_t>(a[i].qs[j]) * v0 + static_cast<int32_t>(a[i].qs[j + 16]) * v1;
        }
        sum += static_cast<float>(s) * (fp16_to_f32(a[i].d) * fp16_to_f32(b[i].d));
    }
    return sum;
}
inline void dot_q4_0_q8_0_1x4(const BlockQ8_0* a, const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3, int nb, float out[4]) noexcept {
    out[0] = dot_q4_0_q8_0_1x1(a, b0, nb); out[1] = dot_q4_0_q8_0_1x1(a, b1, nb);
    out[2] = dot_q4_0_q8_0_1x1(a, b2, nb); out[3] = dot_q4_0_q8_0_1x1(a, b3, nb);
}
inline void dot_q4_0_q8_0_2x4(const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ4_0* b0, const BlockQ4_0* b1, const BlockQ4_0* b2, const BlockQ4_0* b3, int nb, float out[2][4]) noexcept {
    dot_q4_0_q8_0_1x4(a0, b0, b1, b2, b3, nb, out[0]);
    dot_q4_0_q8_0_1x4(a1, b0, b1, b2, b3, nb, out[1]);
}
inline void dot_q4_0_q8_0_4x2(const BlockQ8_0* a0, const BlockQ8_0* a1, const BlockQ8_0* a2, const BlockQ8_0* a3, const BlockQ4_0* b0, const BlockQ4_0* b1, int nb, float out[4][2]) noexcept {
    const BlockQ8_0* as[4] = {a0, a1, a2, a3};
    for (int r = 0; r < 4; ++r) {
        out[r][0] = dot_q4_0_q8_0_1x1(as[r], b0, nb);
        out[r][1] = dot_q4_0_q8_0_1x1(as[r], b1, nb);
    }
}
#endif

// Multi-row tiled GEMV/GEMM dispatchers for GGML Q8_0 and Q4_0 Linear layers
inline void linear_mv_q8_0(const BlockQ8_0* qx, const LinearI8& lin, float* y) noexcept {
    const int N = lin.N, nb = lin.K / QK_BLOCK;
    int n = 0;
    for (; n + 4 <= N; n += 4) {
        float acc[4];
        dot_q8_0_q8_0_1x4(
            qx,
            lin.wq8 + static_cast<size_t>(n) * nb, lin.wq8 + static_cast<size_t>(n + 1) * nb,
            lin.wq8 + static_cast<size_t>(n + 2) * nb, lin.wq8 + static_cast<size_t>(n + 3) * nb,
            nb, acc);
        y[n] = acc[0] + lin.bias[n]; y[n + 1] = acc[1] + lin.bias[n + 1];
        y[n + 2] = acc[2] + lin.bias[n + 2]; y[n + 3] = acc[3] + lin.bias[n + 3];
    }
    for (; n < N; ++n) {
        y[n] = dot_q8_0_q8_0_1x1(qx, lin.wq8 + static_cast<size_t>(n) * nb, nb) + lin.bias[n];
    }
}

inline void linear_mm_q8_0(const BlockQ8_0* qx, int M, const LinearI8& lin, float* y) noexcept {
    const int N = lin.N, nb = lin.K / QK_BLOCK;
    int m = 0;
    for (; m + 4 <= M; m += 4) {
        const BlockQ8_0* a0 = qx + static_cast<size_t>(m) * nb;
        const BlockQ8_0* a1 = qx + static_cast<size_t>(m + 1) * nb;
        const BlockQ8_0* a2 = qx + static_cast<size_t>(m + 2) * nb;
        const BlockQ8_0* a3 = qx + static_cast<size_t>(m + 3) * nb;
        float* y0 = y + static_cast<size_t>(m) * N;
        float* y1 = y + static_cast<size_t>(m + 1) * N;
        float* y2 = y + static_cast<size_t>(m + 2) * N;
        float* y3 = y + static_cast<size_t>(m + 3) * N;
        int n = 0;
        for (; n + 2 <= N; n += 2) {
            float acc[4][2];
            dot_q8_0_q8_0_4x2(a0, a1, a2, a3, lin.wq8 + static_cast<size_t>(n) * nb, lin.wq8 + static_cast<size_t>(n + 1) * nb, nb, acc);
            const float b0 = lin.bias[n], b1 = lin.bias[n + 1];
            y0[n] = acc[0][0] + b0; y0[n + 1] = acc[0][1] + b1;
            y1[n] = acc[1][0] + b0; y1[n + 1] = acc[1][1] + b1;
            y2[n] = acc[2][0] + b0; y2[n + 1] = acc[2][1] + b1;
            y3[n] = acc[3][0] + b0; y3[n + 1] = acc[3][1] + b1;
        }
        for (; n < N; ++n) {
            const BlockQ8_0* bn = lin.wq8 + static_cast<size_t>(n) * nb;
            const float bi = lin.bias[n];
            y0[n] = dot_q8_0_q8_0_1x1(a0, bn, nb) + bi;
            y1[n] = dot_q8_0_q8_0_1x1(a1, bn, nb) + bi;
            y2[n] = dot_q8_0_q8_0_1x1(a2, bn, nb) + bi;
            y3[n] = dot_q8_0_q8_0_1x1(a3, bn, nb) + bi;
        }
    }
    for (; m + 2 <= M; m += 2) {
        const BlockQ8_0* a0 = qx + static_cast<size_t>(m) * nb;
        const BlockQ8_0* a1 = qx + static_cast<size_t>(m + 1) * nb;
        float* y0 = y + static_cast<size_t>(m) * N;
        float* y1 = y + static_cast<size_t>(m + 1) * N;
        int n = 0;
        for (; n + 4 <= N; n += 4) {
            float acc[2][4];
            dot_q8_0_q8_0_2x4(a0, a1,
                lin.wq8 + static_cast<size_t>(n) * nb, lin.wq8 + static_cast<size_t>(n + 1) * nb,
                lin.wq8 + static_cast<size_t>(n + 2) * nb, lin.wq8 + static_cast<size_t>(n + 3) * nb, nb, acc);
            for (int c = 0; c < 4; ++c) {
                y0[n + c] = acc[0][c] + lin.bias[n + c];
                y1[n + c] = acc[1][c] + lin.bias[n + c];
            }
        }
        for (; n < N; ++n) {
            const BlockQ8_0* bn = lin.wq8 + static_cast<size_t>(n) * nb;
            y0[n] = dot_q8_0_q8_0_1x1(a0, bn, nb) + lin.bias[n];
            y1[n] = dot_q8_0_q8_0_1x1(a1, bn, nb) + lin.bias[n];
        }
    }
    if (m < M) linear_mv_q8_0(qx + static_cast<size_t>(m) * nb, lin, y + static_cast<size_t>(m) * N);
}

inline void linear_mv_q4_0(const BlockQ8_0* qx, const LinearI8& lin, float* y) noexcept {
    const int N = lin.N, nb = lin.K / QK_BLOCK;
    int n = 0;
    for (; n + 4 <= N; n += 4) {
        float acc[4];
        dot_q4_0_q8_0_1x4(
            qx,
            lin.wq4 + static_cast<size_t>(n) * nb, lin.wq4 + static_cast<size_t>(n + 1) * nb,
            lin.wq4 + static_cast<size_t>(n + 2) * nb, lin.wq4 + static_cast<size_t>(n + 3) * nb,
            nb, acc);
        y[n] = acc[0] + lin.bias[n]; y[n + 1] = acc[1] + lin.bias[n + 1];
        y[n + 2] = acc[2] + lin.bias[n + 2]; y[n + 3] = acc[3] + lin.bias[n + 3];
    }
    for (; n < N; ++n) {
        y[n] = dot_q4_0_q8_0_1x1(qx, lin.wq4 + static_cast<size_t>(n) * nb, nb) + lin.bias[n];
    }
}

inline void linear_mm_q4_0(const BlockQ8_0* qx, int M, const LinearI8& lin, float* y) noexcept {
    const int N = lin.N, nb = lin.K / QK_BLOCK;
    int m = 0;
    for (; m + 4 <= M; m += 4) {
        const BlockQ8_0* a0 = qx + static_cast<size_t>(m) * nb;
        const BlockQ8_0* a1 = qx + static_cast<size_t>(m + 1) * nb;
        const BlockQ8_0* a2 = qx + static_cast<size_t>(m + 2) * nb;
        const BlockQ8_0* a3 = qx + static_cast<size_t>(m + 3) * nb;
        float* y0 = y + static_cast<size_t>(m) * N;
        float* y1 = y + static_cast<size_t>(m + 1) * N;
        float* y2 = y + static_cast<size_t>(m + 2) * N;
        float* y3 = y + static_cast<size_t>(m + 3) * N;
        int n = 0;
        for (; n + 2 <= N; n += 2) {
            float acc[4][2];
            dot_q4_0_q8_0_4x2(a0, a1, a2, a3, lin.wq4 + static_cast<size_t>(n) * nb, lin.wq4 + static_cast<size_t>(n + 1) * nb, nb, acc);
            const float b0 = lin.bias[n], b1 = lin.bias[n + 1];
            y0[n] = acc[0][0] + b0; y0[n + 1] = acc[0][1] + b1;
            y1[n] = acc[1][0] + b0; y1[n + 1] = acc[1][1] + b1;
            y2[n] = acc[2][0] + b0; y2[n + 1] = acc[2][1] + b1;
            y3[n] = acc[3][0] + b0; y3[n + 1] = acc[3][1] + b1;
        }
        for (; n < N; ++n) {
            const BlockQ4_0* bn = lin.wq4 + static_cast<size_t>(n) * nb;
            const float bi = lin.bias[n];
            y0[n] = dot_q4_0_q8_0_1x1(a0, bn, nb) + bi;
            y1[n] = dot_q4_0_q8_0_1x1(a1, bn, nb) + bi;
            y2[n] = dot_q4_0_q8_0_1x1(a2, bn, nb) + bi;
            y3[n] = dot_q4_0_q8_0_1x1(a3, bn, nb) + bi;
        }
    }
    for (; m + 2 <= M; m += 2) {
        const BlockQ8_0* a0 = qx + static_cast<size_t>(m) * nb;
        const BlockQ8_0* a1 = qx + static_cast<size_t>(m + 1) * nb;
        float* y0 = y + static_cast<size_t>(m) * N;
        float* y1 = y + static_cast<size_t>(m + 1) * N;
        int n = 0;
        for (; n + 4 <= N; n += 4) {
            float acc[2][4];
            dot_q4_0_q8_0_2x4(a0, a1,
                lin.wq4 + static_cast<size_t>(n) * nb, lin.wq4 + static_cast<size_t>(n + 1) * nb,
                lin.wq4 + static_cast<size_t>(n + 2) * nb, lin.wq4 + static_cast<size_t>(n + 3) * nb, nb, acc);
            for (int c = 0; c < 4; ++c) {
                y0[n + c] = acc[0][c] + lin.bias[n + c];
                y1[n + c] = acc[1][c] + lin.bias[n + c];
            }
        }
        for (; n < N; ++n) {
            const BlockQ4_0* bn = lin.wq4 + static_cast<size_t>(n) * nb;
            y0[n] = dot_q4_0_q8_0_1x1(a0, bn, nb) + lin.bias[n];
            y1[n] = dot_q4_0_q8_0_1x1(a1, bn, nb) + lin.bias[n];
        }
    }
    if (m < M) linear_mv_q4_0(qx + static_cast<size_t>(m) * nb, lin, y + static_cast<size_t>(m) * N);
}

// SIMD int8 x f32 dot product (used by CtxModel candidate scoring)
inline float dot_i8_f32(const int8_t* w, const float* x, int n) noexcept {
#if defined(TLM_USE_AVX2) || defined(TLM_USE_AVX512)
    __m256 acc = _mm256_setzero_ps();
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        __m128i w8 = _mm_loadl_epi64(reinterpret_cast<const __m128i*>(w + i));
        __m256 wf = _mm256_cvtepi32_ps(_mm256_cvtepi8_epi32(w8));
        acc = _mm256_fmadd_ps(wf, _mm256_loadu_ps(x + i), acc);
    }
    float s = hsum_ps_256(acc);
    for (; i < n; ++i) s += static_cast<float>(w[i]) * x[i];
    return s;
#elif defined(TLM_USE_NEON)
    float32x4_t acc0 = vdupq_n_f32(0.0f), acc1 = vdupq_n_f32(0.0f);
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        int16x8_t w16 = vmovl_s8(vld1_s8(w + i));
        float32x4_t wf0 = vcvtq_f32_s32(vmovl_s16(vget_low_s16(w16)));
        float32x4_t wf1 = vcvtq_f32_s32(vmovl_s16(vget_high_s16(w16)));
        acc0 = neon_fma_f32(acc0, wf0, vld1q_f32(x + i));
        acc1 = neon_fma_f32(acc1, wf1, vld1q_f32(x + i + 4));
    }
    float s = hsum_f32_neon(vaddq_f32(acc0, acc1));
    for (; i < n; ++i) s += static_cast<float>(w[i]) * x[i];
    return s;
#else
    float s = 0.0f;
    for (int i = 0; i < n; ++i) s += static_cast<float>(w[i]) * x[i];
    return s;
#endif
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

namespace detail {

template <bool HasBias, typename IndexFn>
inline void attend_core(
    const float* q, const float* k, const float* v, int len,
    const float* key_bias,
    int heads, int D, float* out, float* sc,
    IndexFn&& index_fn)
{
    if constexpr (!HasBias) (void)key_bias;
    const int dk = D / heads;
    const float scale = 1.0f / std::sqrt(static_cast<float>(dk));
    for (int h = 0; h < heads; ++h) {
        const int ho = h * dk;
        const float* qh = q + ho;
        float mx = -std::numeric_limits<float>::infinity();
        for (int j = 0; j < len; ++j) {
            const size_t idx = static_cast<size_t>(index_fn(j));
            float s = dot_f32(qh, k + idx * D + ho, dk) * scale;
            if constexpr (HasBias) {
                if (key_bias) s += key_bias[j];
            }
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
            const size_t idx = static_cast<size_t>(index_fn(j));
            const float* vh = v + idx * D + ho;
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

} // namespace detail

// Single-query multi-head attention over `len` keys/values [len, D] with optional key mask
inline void attend_single(
    const float* q, const float* k, const float* v, int len,
    const float* key_bias, // nullptr or float[len]
    int heads, int D, float* out, float* sc)
{
    detail::attend_core<true>(
        q, k, v, len, key_bias, heads, D, out, sc,
        [](int j) { return j; });
}

// Single-query multi-head attention over indexed keys/values k[indices[j]], v[indices[j]] in order j = 0..len-1.
// Bit-identical to attend_single when indices[0..len-1] lists ancestor nodes in depth order 0..depth[u].
inline void attend_indexed(
    const float* q, const float* k, const float* v,
    const int32_t* indices, int len,
    int heads, int D, float* out, float* sc)
{
    detail::attend_core<false>(
        q, k, v, len, nullptr, heads, D, out, sc,
        [indices](int j) { return indices[j]; });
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


// Bounded LRU cache of pre-allocated EncState slots (cross-keystroke backspace/repeat/rescore caching
// with 100% bit-exact outputs and zero steady-state heap allocations on both hits and misses).
struct EncCache {
    struct Slot {
        EncState state;
        uint64_t stamp = 0;
        bool valid = false;
    };
    std::vector<Slot> slots;
    uint64_t clock = 0;
    uint64_t hits = 0;
    uint64_t misses = 0;

    explicit EncCache(size_t capacity = 16) : slots(capacity > 0 ? capacity : 1) {}

    void clear() noexcept {
        for (auto& s : slots) { s.valid = false; s.stamp = 0; }
        clock = 0;
        hits = 0;
        misses = 0;
    }

    const EncState* find(const int32_t* src_ids, int S) noexcept {
        for (auto& s : slots) {
            if (s.valid && static_cast<int>(s.state.src_ids.size()) == S &&
                (S == 0 || std::memcmp(s.state.src_ids.data(), src_ids, static_cast<size_t>(S) * sizeof(int32_t)) == 0)) {
                s.stamp = ++clock;
                ++hits;
                return &s.state;
            }
        }
        return nullptr;
    }

    Slot& acquire_victim() noexcept {
        size_t best = 0;
        for (size_t i = 0; i < slots.size(); ++i) {
            if (!slots[i].valid) { best = i; break; }
            if (slots[i].stamp < slots[best].stamp) best = i;
        }
        ++misses;
        slots[best].stamp = ++clock;
        slots[best].valid = true;
        return slots[best];
    }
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
    mutable EncCache enc_cache;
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

    void clear_enc_cache() const noexcept { enc_cache.clear(); }

    // Zero-allocation encoder reusing caller-owned EncState buffers (with lock-free cancellation)
    bool encode_into(const int32_t* src_ids, int S, EncState& st, CancelToken cancel = {}) const {
        if (cancel.cancelled()) return false;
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
            if (cancel.cancelled()) return false;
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

        if (cancel.cancelled()) return false;

        st.mem.resize(static_cast<size_t>(S) * D);
        for (int i = 0; i < S; ++i) ne.apply(x.data() + static_cast<size_t>(i) * D, st.mem.data() + static_cast<size_t>(i) * D);

        // Precompute cross-attention K/V for all decoder layers
        st.ck.resize(n_dec);
        st.cv.resize(n_dec);
        qv.quantize(st.mem.data(), S * D);
        for (int li = 0; li < n_dec; ++li) {
            if (cancel.cancelled()) return false;
            st.ck[li].resize(static_cast<size_t>(S) * D);
            st.cv[li].resize(static_cast<size_t>(S) * D);
            linear_mm_quant(qv, S, dec[li].ck, st.ck[li].data());
            linear_mm_quant(qv, S, dec[li].cv, st.cv[li].data());
        }
        return true;
    }

    EncState encode(const int32_t* src_ids, int S, CancelToken cancel = {}, bool* out_cancelled = nullptr) const {
        if (out_cancelled) *out_cancelled = false;
        EncState st;
        if (!encode_into(src_ids, S, st, cancel)) {
            if (out_cancelled) *out_cancelled = true;
            return {};
        }
        return st;
    }

    // Cached encoder: O(1) hit on repeated src_ids (backspace, repeat, rescore),
    // zero steady-state allocations on miss, and safe rollback on cancellation.
    const EncState* encode_cached(
        const int32_t* src_ids, int S, EncCache& cache,
        CancelToken cancel = {}, bool* out_cancelled = nullptr
    ) const {
        if (out_cancelled) *out_cancelled = false;
        if (cancel.cancelled()) {
            if (out_cancelled) *out_cancelled = true;
            return nullptr;
        }
        if (const EncState* hit = cache.find(src_ids, S)) return hit;
        auto& slot = cache.acquire_victim();
        if (!encode_into(src_ids, S, slot.state, cancel)) {
            slot.valid = false;
            if (out_cancelled) *out_cancelled = true;
            return nullptr;
        }
        return &slot.state;
    }

    const EncState* encode_cached(
        const int32_t* src_ids, int S,
        CancelToken cancel = {}, bool* out_cancelled = nullptr
    ) const {
        return encode_cached(src_ids, S, enc_cache, cancel, out_cancelled);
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
            float s = dot_i8_f32(eq, scratch.hh.data(), D);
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
