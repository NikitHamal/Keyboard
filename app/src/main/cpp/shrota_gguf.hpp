#pragma once
// Zero-dependency C++17 inference engine for Shrota ASR GGUF v3 models:
//   - "shrota-conformer": unified offline + stateful chunk-streaming Conformer-CTC
//   - "shrota-aed":       teacher-forced AuxAED N-best hypothesis rescorer
//
// v4 Architecture (zero-copy u8×i8 + SIMD DynamicQuantizeLinear + SIMD fast_exp):
//   - Hardened, bounds-checked GGUF v3 loader (zero-copy LinearI8 views into owned_buf)
//   - Exact ONNX DynamicQuantizeLinear (per-tensor uint8 affine), SIMD-vectorized
//     across AVX-512F/BW (16-wide), AVX2 (16-wide), and WASM SIMD128 (4-wide)
//   - Zero-saturation, zero-spill MatMulInteger (u8×i8 -> int32):
//       * AVX-512F+BW: 4×4 16-bit widening + _mm512_madd_epi16 (16 ZMM accumulators)
//       * AVX2:        2×4 16-bit widening + _mm256_madd_epi16
//       * WASM SIMD128: 2×4 wasm_i32x4_dot_i16x8 on panels packed to int16 once per tile
//       * ARM64 NEON / Scalar fallback: exact int32
//   - High-accuracy SIMD fast_exp_f32 (< 4e-6 rel error) for SiLU, GLU, Softmax, LogSoftmax
//   - Repacked Subsample4x im2col + tiled SIMD SGEMM + vectorized MHSA/AED axpy
//   - In-place streaming KV/conv/subsampling caches (zero per-chunk copies)
//   - AED cross-attention K/V precomputed once per utterance (N× less work)
//   - Deterministic native thread pool (bit-identical 1T vs NT results)

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <string>
#include <type_traits>
#include <unordered_map>
#include <utility>
#include <vector>

#if defined(__AVX512F__) && defined(__AVX512BW__)
#include <immintrin.h>
#define SHROTA_USE_AVX512 1
#define SHROTA_USE_AVX2 1
#elif defined(__AVX2__)
#include <immintrin.h>
#define SHROTA_USE_AVX2 1
#elif defined(__wasm_simd128__)
#include <wasm_simd128.h>
#define SHROTA_USE_SIMD128 1
#define SHROTA_USE_WASM 1
#elif defined(__ARM_NEON) && defined(__aarch64__)
#include <arm_neon.h>
#define SHROTA_USE_SIMD128 1  // same 128-bit float kernels as WASM, through the mapping below
#define SHROTA_USE_NEON 1
#endif

#if !defined(__EMSCRIPTEN__)
#include <atomic>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>
#endif

namespace shrota {

#if defined(SHROTA_USE_NEON)
// The WASM SIMD operations the 128-bit kernels use, on NEON. Products and sums round separately, as in WASM,
// so both targets run the same arithmetic.
using v128_t = float32x4_t;
#define SHROTA_S32(v) vreinterpretq_s32_f32(v)
#define SHROTA_F32(v) vreinterpretq_f32_s32(v)
inline v128_t wasm_v128_load(const void* p) { return vld1q_f32(static_cast<const float*>(p)); }
inline v128_t wasm_v128_load32_splat(const void* p) { return vld1q_dup_f32(static_cast<const float*>(p)); }
inline void wasm_v128_store(void* p, v128_t v) { vst1q_f32(static_cast<float*>(p), v); }
inline v128_t wasm_f32x4_splat(float v) { return vdupq_n_f32(v); }
inline v128_t wasm_i32x4_splat(int32_t v) { return SHROTA_F32(vdupq_n_s32(v)); }
inline v128_t wasm_f32x4_add(v128_t a, v128_t b) { return vaddq_f32(a, b); }
inline v128_t wasm_f32x4_sub(v128_t a, v128_t b) { return vsubq_f32(a, b); }
inline v128_t wasm_f32x4_mul(v128_t a, v128_t b) { return vmulq_f32(a, b); }
inline v128_t wasm_f32x4_div(v128_t a, v128_t b) { return vdivq_f32(a, b); }
inline v128_t wasm_f32x4_min(v128_t a, v128_t b) { return vminq_f32(a, b); }
inline v128_t wasm_f32x4_max(v128_t a, v128_t b) { return vmaxq_f32(a, b); }
inline v128_t wasm_f32x4_abs(v128_t a) { return vabsq_f32(a); }
inline v128_t wasm_f32x4_neg(v128_t a) { return vnegq_f32(a); }
inline v128_t wasm_f32x4_nearest(v128_t a) { return vrndnq_f32(a); }
inline v128_t wasm_f32x4_gt(v128_t a, v128_t b) { return vreinterpretq_f32_u32(vcgtq_f32(a, b)); }
inline v128_t wasm_v128_and(v128_t a, v128_t b) { return SHROTA_F32(vandq_s32(SHROTA_S32(a), SHROTA_S32(b))); }
inline v128_t wasm_v128_or(v128_t a, v128_t b) { return SHROTA_F32(vorrq_s32(SHROTA_S32(a), SHROTA_S32(b))); }
inline v128_t wasm_v128_bitselect(v128_t a, v128_t b, v128_t m) { return vbslq_f32(vreinterpretq_u32_f32(m), a, b); }
inline v128_t wasm_i32x4_add(v128_t a, v128_t b) { return SHROTA_F32(vaddq_s32(SHROTA_S32(a), SHROTA_S32(b))); }
inline v128_t wasm_i32x4_min(v128_t a, v128_t b) { return SHROTA_F32(vminq_s32(SHROTA_S32(a), SHROTA_S32(b))); }
inline v128_t wasm_i32x4_max(v128_t a, v128_t b) { return SHROTA_F32(vmaxq_s32(SHROTA_S32(a), SHROTA_S32(b))); }
inline v128_t wasm_i32x4_shl(v128_t a, int n) { return SHROTA_F32(vshlq_s32(SHROTA_S32(a), vdupq_n_s32(n))); }
inline v128_t wasm_i32x4_trunc_sat_f32x4(v128_t a) { return SHROTA_F32(vcvtq_s32_f32(a)); }
inline v128_t wasm_u16x8_narrow_i32x4(v128_t a, v128_t b) {
    return vreinterpretq_f32_u16(vcombine_u16(vqmovun_s32(SHROTA_S32(a)), vqmovun_s32(SHROTA_S32(b))));
}
inline v128_t wasm_u8x16_narrow_i16x8(v128_t a, v128_t b) {
    return vreinterpretq_f32_u8(vcombine_u8(vqmovun_s16(vreinterpretq_s16_f32(a)), vqmovun_s16(vreinterpretq_s16_f32(b))));
}
#undef SHROTA_S32
#undef SHROTA_F32
#define wasm_f32x4_extract_lane(v, i) vgetq_lane_f32(v, i)
#define wasm_i32x4_shuffle(a, b, i, j, k, l) __builtin_shufflevector(a, b, i, j, k, l)
#define wasm_i64x2_shuffle(a, b, i, j) \
    __builtin_shufflevector(a, b, 2 * (i), 2 * (i) + 1, 2 * (j), 2 * (j) + 1)
#endif

// Columns per strip of interleaved int8 weights; only on CPUs with a four-byte dot-product instruction.
#if defined(SHROTA_USE_AVX512) && defined(__AVX512VNNI__)
#define SHROTA_PACKED_WEIGHTS 1
constexpr int kPackLanes = 16;
#elif defined(SHROTA_USE_AVX2) && !defined(SHROTA_USE_AVX512) && defined(__AVXVNNI__)
#define SHROTA_PACKED_WEIGHTS 1
constexpr int kPackLanes = 8;
#elif defined(SHROTA_USE_NEON) && defined(__ARM_FEATURE_DOTPROD)
#define SHROTA_PACKED_WEIGHTS 1
constexpr int kPackLanes = 4;
#endif

constexpr uint32_t GGUF_MAGIC = 0x46554747u; // "GGUF"
constexpr uint32_t GGML_TYPE_F32 = 0;
constexpr uint32_t GGML_TYPE_F16 = 1;
constexpr uint32_t GGML_TYPE_I8 = 24;

constexpr uint32_t GGUF_TYPE_UINT32 = 4;
constexpr uint32_t GGUF_TYPE_INT32 = 5;
constexpr uint32_t GGUF_TYPE_FLOAT32 = 6;
constexpr uint32_t GGUF_TYPE_STRING = 8;

// ============================================================================
// High-accuracy SIMD fast_exp_f32 (Cody-Waite range reduction, deg-5 Horner)
// Relative error < 4e-6 on [-88, 88]; safe clamping prevents NaN/Inf.
// ============================================================================
inline float fast_exp_f32(float x) {
    if (x < -88.0f) return 0.0f;
    if (x > 88.0f) x = 88.0f;
    constexpr float log2e = 1.44269504088896341f;
    constexpr float ln2_hi = 0.693145751953125f;
    constexpr float ln2_lo = 1.428606765330187045e-6f;
    float kf = std::nearbyintf(x * log2e);
    float r = (x - kf * ln2_hi) - kf * ln2_lo;
    float p = 1.0f / 120.0f;
    p = p * r + 1.0f / 24.0f;
    p = p * r + 1.0f / 6.0f;
    p = p * r + 0.5f;
    p = p * r + 1.0f;
    p = p * r + 1.0f;
    int32_t ki = static_cast<int32_t>(kf) + 127;
    ki = ki < 0 ? 0 : (ki > 255 ? 255 : ki);
    uint32_t bits = static_cast<uint32_t>(ki) << 23;
    float pow2;
    std::memcpy(&pow2, &bits, 4);
    return p * pow2;
}

#if defined(SHROTA_USE_AVX512)
inline __m512 fast_exp_avx512(__m512 x) {
    x = _mm512_max_ps(_mm512_set1_ps(-88.0f), _mm512_min_ps(_mm512_set1_ps(88.0f), x));
    const __m512 log2e = _mm512_set1_ps(1.44269504088896341f);
    const __m512 ln2_hi = _mm512_set1_ps(0.693145751953125f);
    const __m512 ln2_lo = _mm512_set1_ps(1.428606765330187045e-6f);
    __m512 kf = _mm512_roundscale_ps(_mm512_mul_ps(x, log2e), _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC);
    __m512 r = _mm512_fnmadd_ps(kf, ln2_lo, _mm512_fnmadd_ps(kf, ln2_hi, x));
    __m512 p = _mm512_set1_ps(1.0f / 120.0f);
    p = _mm512_fmadd_ps(p, r, _mm512_set1_ps(1.0f / 24.0f));
    p = _mm512_fmadd_ps(p, r, _mm512_set1_ps(1.0f / 6.0f));
    p = _mm512_fmadd_ps(p, r, _mm512_set1_ps(0.5f));
    p = _mm512_fmadd_ps(p, r, _mm512_set1_ps(1.0f));
    p = _mm512_fmadd_ps(p, r, _mm512_set1_ps(1.0f));
    __m512i ki = _mm512_add_epi32(_mm512_cvtps_epi32(kf), _mm512_set1_epi32(127));
    ki = _mm512_max_epi32(_mm512_setzero_si512(), _mm512_min_epi32(_mm512_set1_epi32(255), ki));
    __m512 pow2 = _mm512_castsi512_ps(_mm512_slli_epi32(ki, 23));
    return _mm512_mul_ps(p, pow2);
}
#endif

#if defined(SHROTA_USE_AVX2)
inline __m256 fast_exp_avx2(__m256 x) {
    x = _mm256_max_ps(_mm256_set1_ps(-88.0f), _mm256_min_ps(_mm256_set1_ps(88.0f), x));
    const __m256 log2e = _mm256_set1_ps(1.44269504088896341f);
    const __m256 ln2_hi = _mm256_set1_ps(0.693145751953125f);
    const __m256 ln2_lo = _mm256_set1_ps(1.428606765330187045e-6f);
    __m256 kf = _mm256_round_ps(_mm256_mul_ps(x, log2e), _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC);
    __m256 r = _mm256_fnmadd_ps(kf, ln2_lo, _mm256_fnmadd_ps(kf, ln2_hi, x));
    __m256 p = _mm256_set1_ps(1.0f / 120.0f);
    p = _mm256_fmadd_ps(p, r, _mm256_set1_ps(1.0f / 24.0f));
    p = _mm256_fmadd_ps(p, r, _mm256_set1_ps(1.0f / 6.0f));
    p = _mm256_fmadd_ps(p, r, _mm256_set1_ps(0.5f));
    p = _mm256_fmadd_ps(p, r, _mm256_set1_ps(1.0f));
    p = _mm256_fmadd_ps(p, r, _mm256_set1_ps(1.0f));
    __m256i ki = _mm256_add_epi32(_mm256_cvtps_epi32(kf), _mm256_set1_epi32(127));
    ki = _mm256_max_epi32(_mm256_setzero_si256(), _mm256_min_epi32(_mm256_set1_epi32(255), ki));
    __m256 pow2 = _mm256_castsi256_ps(_mm256_slli_epi32(ki, 23));
    return _mm256_mul_ps(p, pow2);
}
#endif

#if defined(SHROTA_USE_SIMD128)
inline v128_t fast_exp_wasm(v128_t x) {
    x = wasm_f32x4_max(wasm_f32x4_splat(-88.0f), wasm_f32x4_min(wasm_f32x4_splat(88.0f), x));
    const v128_t log2e = wasm_f32x4_splat(1.44269504088896341f);
    const v128_t ln2_hi = wasm_f32x4_splat(0.693145751953125f);
    const v128_t ln2_lo = wasm_f32x4_splat(1.428606765330187045e-6f);
    v128_t kf = wasm_f32x4_nearest(wasm_f32x4_mul(x, log2e));
    v128_t r = wasm_f32x4_sub(wasm_f32x4_sub(x, wasm_f32x4_mul(kf, ln2_hi)), wasm_f32x4_mul(kf, ln2_lo));
    v128_t p = wasm_f32x4_splat(1.0f / 120.0f);
    p = wasm_f32x4_add(wasm_f32x4_mul(p, r), wasm_f32x4_splat(1.0f / 24.0f));
    p = wasm_f32x4_add(wasm_f32x4_mul(p, r), wasm_f32x4_splat(1.0f / 6.0f));
    p = wasm_f32x4_add(wasm_f32x4_mul(p, r), wasm_f32x4_splat(0.5f));
    p = wasm_f32x4_add(wasm_f32x4_mul(p, r), wasm_f32x4_splat(1.0f));
    p = wasm_f32x4_add(wasm_f32x4_mul(p, r), wasm_f32x4_splat(1.0f));
    v128_t ki = wasm_i32x4_add(wasm_i32x4_trunc_sat_f32x4(kf), wasm_i32x4_splat(127));
    ki = wasm_i32x4_max(wasm_i32x4_splat(0), wasm_i32x4_min(wasm_i32x4_splat(255), ki));
    v128_t pow2 = wasm_i32x4_shl(ki, 23);
    return wasm_f32x4_mul(p, pow2);
}
#endif

// Unrolls f(0) ... f(N - 1) at compile time. A plain loop over an array of vector registers makes GCC keep the
// array on the stack; constant indices let it stay in registers.
#define SHROTA_INLINE inline __attribute__((always_inline))
#define SHROTA_NOINLINE __attribute__((noinline))
#define SHROTA_LAMBDA __attribute__((always_inline))
template <class F, int... I>
SHROTA_INLINE void unroll_impl(F&& f, std::integer_sequence<int, I...>) { (f(std::integral_constant<int, I>{}), ...); }
template <int N, class F>
SHROTA_INLINE void unroll(F&& f) { unroll_impl(f, std::make_integer_sequence<int, N>{}); }

// One vector type `fv` of FW floats, for kernels that read the same on every target. fv_madd is fused on x86 and
// two roundings on the 128-bit targets.
#if defined(SHROTA_USE_AVX512)
using fv = __m512;
constexpr int FW = 16;
inline fv fv_load(const float* p) { return _mm512_loadu_ps(p); }
inline void fv_store(float* p, fv v) { _mm512_storeu_ps(p, v); }
inline fv fv_set1(float v) { return _mm512_set1_ps(v); }
inline fv fv_add(fv a, fv b) { return _mm512_add_ps(a, b); }
inline fv fv_mul(fv a, fv b) { return _mm512_mul_ps(a, b); }
inline fv fv_madd(fv a, fv b, fv c) { return _mm512_fmadd_ps(a, b, c); }
inline fv fv_sub(fv a, fv b) { return _mm512_sub_ps(a, b); }
inline fv fv_abs(fv a) { return _mm512_abs_ps(a); }
inline fv fv_copysign(fv a, fv s) {
    return _mm512_castsi512_ps(_mm512_ternarylogic_epi32(_mm512_set1_epi32(INT32_MIN), _mm512_castps_si512(s), _mm512_castps_si512(a), 0xCA));
}
inline fv fv_if_gt(fv a, fv b, fv x, fv y) { return _mm512_mask_blend_ps(_mm512_cmp_ps_mask(a, b, _CMP_GT_OQ), y, x); }
inline fv fv_exp(fv a) { return fast_exp_avx512(a); }
#elif defined(SHROTA_USE_AVX2)
using fv = __m256;
constexpr int FW = 8;
inline fv fv_load(const float* p) { return _mm256_loadu_ps(p); }
inline void fv_store(float* p, fv v) { _mm256_storeu_ps(p, v); }
inline fv fv_set1(float v) { return _mm256_set1_ps(v); }
inline fv fv_add(fv a, fv b) { return _mm256_add_ps(a, b); }
inline fv fv_mul(fv a, fv b) { return _mm256_mul_ps(a, b); }
inline fv fv_madd(fv a, fv b, fv c) { return _mm256_fmadd_ps(a, b, c); }
inline fv fv_sub(fv a, fv b) { return _mm256_sub_ps(a, b); }
inline fv fv_abs(fv a) { return _mm256_andnot_ps(_mm256_set1_ps(-0.0f), a); }
inline fv fv_copysign(fv a, fv s) {
    const fv m = _mm256_set1_ps(-0.0f);
    return _mm256_or_ps(_mm256_andnot_ps(m, a), _mm256_and_ps(m, s));
}
inline fv fv_if_gt(fv a, fv b, fv x, fv y) { return _mm256_blendv_ps(y, x, _mm256_cmp_ps(a, b, _CMP_GT_OQ)); }
inline fv fv_exp(fv a) { return fast_exp_avx2(a); }
#elif defined(SHROTA_USE_SIMD128)
using fv = v128_t;
constexpr int FW = 4;
inline fv fv_load(const float* p) { return wasm_v128_load(p); }
inline void fv_store(float* p, fv v) { wasm_v128_store(p, v); }
inline fv fv_set1(float v) { return wasm_f32x4_splat(v); }
inline fv fv_add(fv a, fv b) { return wasm_f32x4_add(a, b); }
inline fv fv_mul(fv a, fv b) { return wasm_f32x4_mul(a, b); }
inline fv fv_madd(fv a, fv b, fv c) { return wasm_f32x4_add(c, wasm_f32x4_mul(a, b)); }
inline fv fv_sub(fv a, fv b) { return wasm_f32x4_sub(a, b); }
inline fv fv_abs(fv a) { return wasm_f32x4_abs(a); }
inline fv fv_copysign(fv a, fv s) { return wasm_v128_bitselect(s, a, wasm_i32x4_splat(INT32_MIN)); }
inline fv fv_if_gt(fv a, fv b, fv x, fv y) { return wasm_v128_bitselect(x, y, wasm_f32x4_gt(a, b)); }
inline fv fv_exp(fv a) { return fast_exp_wasm(a); }
#else
using fv = float;
constexpr int FW = 1;
inline fv fv_load(const float* p) { return *p; }
inline void fv_store(float* p, fv v) { *p = v; }
inline fv fv_set1(float v) { return v; }
inline fv fv_add(fv a, fv b) { return a + b; }
inline fv fv_mul(fv a, fv b) { return a * b; }
inline fv fv_madd(fv a, fv b, fv c) { return a * b + c; }
inline fv fv_sub(fv a, fv b) { return a - b; }
inline fv fv_abs(fv a) { return std::fabs(a); }
inline fv fv_copysign(fv a, fv s) { return std::copysign(a, s); }
inline fv fv_if_gt(fv a, fv b, fv x, fv y) { return a > b ? x : y; }
inline fv fv_exp(fv a) { return fast_exp_f32(a); }
#endif

inline void silu_vec(float* x, size_t n) {
    size_t i = 0;
#if defined(SHROTA_USE_AVX512)
    const __m512 one = _mm512_set1_ps(1.0f);
    const __m512 neg = _mm512_set1_ps(-1.0f);
    for (; i + 16 <= n; i += 16) {
        __m512 v = _mm512_loadu_ps(x + i);
        __m512 e = fast_exp_avx512(_mm512_mul_ps(v, neg));
        _mm512_storeu_ps(x + i, _mm512_div_ps(v, _mm512_add_ps(one, e)));
    }
#elif defined(SHROTA_USE_AVX2)
    const __m256 one = _mm256_set1_ps(1.0f);
    const __m256 neg = _mm256_set1_ps(-1.0f);
    for (; i + 8 <= n; i += 8) {
        __m256 v = _mm256_loadu_ps(x + i);
        __m256 e = fast_exp_avx2(_mm256_mul_ps(v, neg));
        _mm256_storeu_ps(x + i, _mm256_div_ps(v, _mm256_add_ps(one, e)));
    }
#elif defined(SHROTA_USE_SIMD128)
    const v128_t one = wasm_f32x4_splat(1.0f);
    for (; i + 4 <= n; i += 4) {
        v128_t v = wasm_v128_load(x + i);
        v128_t e = fast_exp_wasm(wasm_f32x4_neg(v));
        wasm_v128_store(x + i, wasm_f32x4_div(v, wasm_f32x4_add(one, e)));
    }
#endif
    for (; i < n; ++i) x[i] = x[i] / (1.0f + fast_exp_f32(-x[i]));
}

inline void sigmoid_mul_vec(const float* u, const float* g, float* out, int n) {
    int i = 0;
#if defined(SHROTA_USE_AVX512)
    const __m512 one = _mm512_set1_ps(1.0f);
    const __m512 neg = _mm512_set1_ps(-1.0f);
    for (; i + 16 <= n; i += 16) {
        __m512 vu = _mm512_loadu_ps(u + i);
        __m512 vg = _mm512_loadu_ps(g + i);
        __m512 e = fast_exp_avx512(_mm512_mul_ps(vg, neg));
        _mm512_storeu_ps(out + i, _mm512_div_ps(vu, _mm512_add_ps(one, e)));
    }
#elif defined(SHROTA_USE_AVX2)
    const __m256 one = _mm256_set1_ps(1.0f);
    const __m256 neg = _mm256_set1_ps(-1.0f);
    for (; i + 8 <= n; i += 8) {
        __m256 vu = _mm256_loadu_ps(u + i);
        __m256 vg = _mm256_loadu_ps(g + i);
        __m256 e = fast_exp_avx2(_mm256_mul_ps(vg, neg));
        _mm256_storeu_ps(out + i, _mm256_div_ps(vu, _mm256_add_ps(one, e)));
    }
#elif defined(SHROTA_USE_SIMD128)
    const v128_t one = wasm_f32x4_splat(1.0f);
    for (; i + 4 <= n; i += 4) {
        v128_t vu = wasm_v128_load(u + i);
        v128_t vg = wasm_v128_load(g + i);
        v128_t e = fast_exp_wasm(wasm_f32x4_neg(vg));
        wasm_v128_store(out + i, wasm_f32x4_div(vu, wasm_f32x4_add(one, e)));
    }
#endif
    for (; i < n; ++i) out[i] = u[i] / (1.0f + fast_exp_f32(-g[i]));
}

inline float gelu_exact(float x) {
    return 0.5f * x * (1.0f + std::erff(x * 0.70710678118654752440f));
}

// In-place GELU with a minimax erf (max abs error 6.3e-7); scalar erff used to dominate AED rescoring time.
inline void gelu_vec(float* x, size_t n) {
    const auto c = [](float v) { return fv_set1(v); };
    size_t i = 0;
    for (; i + FW <= n; i += FW) {
        const fv v = fv_load(x + i);
        const fv z = fv_mul(v, c(0.70710678118654752440f));
        const fv a = fv_abs(z), s = fv_mul(z, z);
        fv q = fv_madd(c(-5.99104969e-4f), s, c(4.99339588e-3f));
        q = fv_madd(q, s, c(-2.67667342e-2f));
        q = fv_madd(q, s, c(1.12818025e-1f));
        q = fv_madd(q, s, c(-3.76124859e-1f));
        q = fv_madd(q, s, c(1.28379151e-1f));
        const fv small = fv_madd(q, z, z);
        fv r = fv_madd(c(1.72948930e-5f), a, c(-3.83208680e-4f));
        r = fv_madd(r, a, c(3.88393435e-3f));
        r = fv_madd(r, a, c(-2.42545605e-2f));
        r = fv_madd(r, a, c(1.06777847e-1f));
        r = fv_madd(r, a, c(6.34846687e-1f));
        r = fv_madd(r, a, c(1.28717512e-1f));
        fv big = fv_sub(c(1.0f), fv_exp(fv_sub(c(0.0f), fv_madd(r, a, a))));
        big = fv_copysign(fv_if_gt(a, c(3.925f), c(1.0f), big), z);
        const fv erf = fv_if_gt(a, c(0.921875f), big, small);
        fv_store(x + i, fv_mul(fv_mul(c(0.5f), v), fv_add(c(1.0f), erf)));
    }
    for (; i < n; ++i) x[i] = gelu_exact(x[i]);
}

// ============================================================================
// Lightweight deterministic ThreadPool (lifetime-safe; no-op on Emscripten)
// ============================================================================
class ThreadPool {
public:
    explicit ThreadPool(int n_threads = 1) { set_threads(n_threads); }
    ~ThreadPool() { shutdown(); }

    ThreadPool(const ThreadPool&) = delete;
    ThreadPool& operator=(const ThreadPool&) = delete;

    int num_threads() const { return n_threads_; }

    void set_threads(int n) {
#if defined(__EMSCRIPTEN__)
        (void)n;
        n_threads_ = 1;
#else
        if (n < 1) n = 1;
        if (n > 32) n = 32;
        if (n == n_threads_) return;
        shutdown();
        n_threads_ = n;
        if (n_threads_ > 1) {
            stop_ = false;
            workers_.reserve(n_threads_ - 1);
            for (int i = 0; i < n_threads_ - 1; ++i) {
                workers_.emplace_back([this]() { worker_loop(); });
            }
        }
#endif
    }

    // `ops` estimates the multiply-adds of the whole loop. Waking and joining the workers costs tens of microseconds,
    // so small loops (every loop of a streaming chunk) run on the calling thread. Results never depend on the split.
    static constexpr int64_t kMinParallelOps = 1 << 20;
    template <typename Fn>
    void parallel_for(int count, int64_t ops, Fn&& fn) {
#if defined(__EMSCRIPTEN__)
        (void)ops;
        for (int i = 0; i < count; ++i) fn(i);
#else
        if (n_threads_ <= 1 || count <= 1 || ops < kMinParallelOps) {
            for (int i = 0; i < count; ++i) fn(i);
            return;
        }
        std::function<void(int)> task = std::ref(fn);
        {
            std::lock_guard<std::mutex> lk(mu_);
            cur_fn_ = &task;
            cur_count_ = count;
            next_idx_.store(0, std::memory_order_relaxed);
            remaining_.store(n_threads_, std::memory_order_relaxed);
            ++epoch_;
        }
        cv_work_.notify_all();
        drain_task(&task, count);
        {
            std::unique_lock<std::mutex> lk(mu_);
            cv_done_.wait(lk, [this]() { return remaining_.load(std::memory_order_acquire) == 0; });
            cur_fn_ = nullptr;
        }
#endif
    }

private:
    int n_threads_ = 1;
#if !defined(__EMSCRIPTEN__)
    std::vector<std::thread> workers_;
    std::mutex mu_;
    std::condition_variable cv_work_;
    std::condition_variable cv_done_;
    bool stop_ = false;
    uint64_t epoch_ = 0;
    std::function<void(int)>* cur_fn_ = nullptr;
    int cur_count_ = 0;
    std::atomic<int> next_idx_{0};
    std::atomic<int> remaining_{0};

    void drain_task(std::function<void(int)>* fn, int count) {
        for (;;) {
            int i = next_idx_.fetch_add(1, std::memory_order_relaxed);
            if (i >= count) break;
            (*fn)(i);
        }
        if (remaining_.fetch_sub(1, std::memory_order_acq_rel) == 1) {
            std::lock_guard<std::mutex> lk(mu_);
            cv_done_.notify_one();
        }
    }

    void worker_loop() {
        uint64_t seen = 0;
        for (;;) {
            std::function<void(int)>* fn = nullptr;
            int count = 0;
            {
                std::unique_lock<std::mutex> lk(mu_);
                cv_work_.wait(lk, [this, seen]() { return stop_ || epoch_ != seen; });
                if (stop_) return;
                seen = epoch_;
                fn = cur_fn_;
                count = cur_count_;
            }
            if (fn) drain_task(fn, count);
            else if (remaining_.fetch_sub(1, std::memory_order_acq_rel) == 1) {
                std::lock_guard<std::mutex> lk(mu_);
                cv_done_.notify_one();
            }
        }
    }

    void shutdown() {
        if (workers_.empty()) return;
        {
            std::lock_guard<std::mutex> lk(mu_);
            stop_ = true;
        }
        cv_work_.notify_all();
        for (auto& t : workers_) {
            if (t.joinable()) t.join();
        }
        workers_.clear();
    }
#else
    void shutdown() {}
#endif
};

// ============================================================================
// Hardened GGUF v3 parser (zero-copy views into backing buffer)
// ============================================================================
struct TensorInfo {
    std::string name;
    std::vector<int64_t> dims;
    uint32_t type = 0;
    uint64_t offset = 0;
    size_t nbytes = 0;
    const uint8_t* ptr = nullptr;

    int64_t numel() const {
        int64_t n = 1;
        for (int64_t d : dims) n *= d;
        return n;
    }
};

struct AlignedByteBuffer {
    uint8_t* ptr = nullptr;
    size_t len = 0;

    AlignedByteBuffer() = default;
    ~AlignedByteBuffer() { reset(); }
    AlignedByteBuffer(const AlignedByteBuffer&) = delete;
    AlignedByteBuffer& operator=(const AlignedByteBuffer&) = delete;
    AlignedByteBuffer(AlignedByteBuffer&& o) noexcept : ptr(o.ptr), len(o.len) {
        o.ptr = nullptr;
        o.len = 0;
    }
    AlignedByteBuffer& operator=(AlignedByteBuffer&& o) noexcept {
        if (this != &o) {
            reset();
            ptr = o.ptr;
            len = o.len;
            o.ptr = nullptr;
            o.len = 0;
        }
        return *this;
    }

    void reset() {
        if (ptr) {
            std::free(ptr);
            ptr = nullptr;
            len = 0;
        }
    }

    bool allocate(size_t n) {
        reset();
        if (n == 0) return true;
        void* p = nullptr;
#if defined(_WIN32)
        p = _aligned_malloc(n, 32);
#else
        if (posix_memalign(&p, 32, n) != 0) p = nullptr;
#endif
        if (!p) return false;
        ptr = static_cast<uint8_t*>(p);
        len = n;
        return true;
    }

    bool assign(const uint8_t* src, size_t n) {
        if (!allocate(n)) return false;
        if (n > 0) std::memcpy(ptr, src, n);
        return true;
    }

    uint8_t* data() { return ptr; }
    const uint8_t* data() const { return ptr; }
    size_t size() const { return len; }
};

struct GGUFFile {
    std::unordered_map<std::string, uint32_t> kv_u32;
    std::unordered_map<std::string, int32_t> kv_i32;
    std::unordered_map<std::string, float> kv_f32;
    std::unordered_map<std::string, std::string> kv_str;
    std::unordered_map<std::string, TensorInfo> tensors;
    AlignedByteBuffer owned_buf;
    std::unordered_map<std::string, bool> claimed;  // tensors rewritten in place
    bool claim(const std::string& name) { return claimed.emplace(name, true).second; }
    const uint8_t* data_base = nullptr;
    size_t data_size = 0;

    static size_t type_size(uint32_t t) {
        switch (t) {
            case GGML_TYPE_F32: return 4;
            case GGML_TYPE_F16: return 2;
            case GGML_TYPE_I8:  return 1;
            default: return 0;
        }
    }

    static bool checked_read(const uint8_t* buf, size_t len, size_t& pos, void* dst, size_t n) {
        if (n > len || pos > len - n) return false;
        if (n > 0) std::memcpy(dst, buf + pos, n);
        pos += n;
        return true;
    }

    static bool read_str(const uint8_t* buf, size_t len, size_t& pos, std::string& out) {
        uint64_t slen = 0;
        if (!checked_read(buf, len, pos, &slen, 8)) return false;
        if (slen > (1u << 24) || slen > len - pos) return false;
        out.assign(reinterpret_cast<const char*>(buf + pos), static_cast<size_t>(slen));
        pos += static_cast<size_t>(slen);
        return true;
    }

    bool parse(const uint8_t* buf, size_t len, std::string& err) {
        if (!buf || len < 24) { err = "buffer too small for GGUF header"; return false; }
        size_t pos = 0;
        uint32_t magic = 0, version = 0;
        uint64_t n_tensors = 0, n_kv = 0;
        if (!checked_read(buf, len, pos, &magic, 4) ||
            !checked_read(buf, len, pos, &version, 4) ||
            !checked_read(buf, len, pos, &n_tensors, 8) ||
            !checked_read(buf, len, pos, &n_kv, 8)) {
            err = "truncated GGUF header"; return false;
        }
        if (magic != GGUF_MAGIC) { err = "invalid GGUF magic"; return false; }
        if (version != 3) { err = "unsupported GGUF version"; return false; }
        if (n_tensors > 100000 || n_kv > 100000) { err = "excessive GGUF counts"; return false; }

        uint32_t alignment = 32;
        for (uint64_t i = 0; i < n_kv; ++i) {
            std::string key;
            uint32_t vtype = 0;
            if (!read_str(buf, len, pos, key) || !checked_read(buf, len, pos, &vtype, 4)) {
                err = "truncated KV entry"; return false;
            }
            if (vtype == GGUF_TYPE_UINT32) {
                uint32_t v = 0;
                if (!checked_read(buf, len, pos, &v, 4)) { err = "truncated u32"; return false; }
                kv_u32[key] = v;
                if (key == "general.alignment" && v > 0 && (v & (v - 1)) == 0) alignment = v;
            } else if (vtype == GGUF_TYPE_INT32) {
                int32_t v = 0;
                if (!checked_read(buf, len, pos, &v, 4)) { err = "truncated i32"; return false; }
                kv_i32[key] = v;
            } else if (vtype == GGUF_TYPE_FLOAT32) {
                float v = 0.0f;
                if (!checked_read(buf, len, pos, &v, 4)) { err = "truncated f32"; return false; }
                kv_f32[key] = v;
            } else if (vtype == GGUF_TYPE_STRING) {
                std::string v;
                if (!read_str(buf, len, pos, v)) { err = "truncated str"; return false; }
                kv_str[key] = std::move(v);
            } else {
                err = "unsupported GGUF KV type: " + std::to_string(vtype);
                return false;
            }
        }

        std::vector<TensorInfo> infos;
        infos.reserve(static_cast<size_t>(n_tensors));
        for (uint64_t i = 0; i < n_tensors; ++i) {
            TensorInfo ti;
            uint32_t n_dims = 0;
            if (!read_str(buf, len, pos, ti.name) || !checked_read(buf, len, pos, &n_dims, 4)) {
                err = "truncated tensor header"; return false;
            }
            if (n_dims == 0 || n_dims > 8) { err = "bad tensor n_dims"; return false; }
            ti.dims.resize(n_dims);
            for (uint32_t d = 0; d < n_dims; ++d) {
                uint64_t dv = 0;
                if (!checked_read(buf, len, pos, &dv, 8)) { err = "truncated tensor dim"; return false; }
                if (dv == 0 || dv > (1ull << 32)) { err = "bad tensor dim"; return false; }
                ti.dims[d] = static_cast<int64_t>(dv);
            }
            if (!checked_read(buf, len, pos, &ti.type, 4) || !checked_read(buf, len, pos, &ti.offset, 8)) {
                err = "truncated tensor meta"; return false;
            }
            size_t tsz = type_size(ti.type);
            if (tsz == 0) { err = "unsupported tensor type: " + std::to_string(ti.type); return false; }
            uint64_t nel = 1;
            for (int64_t d : ti.dims) {
                if (d > 0 && nel > (std::numeric_limits<uint64_t>::max() / static_cast<uint64_t>(d))) {
                    err = "tensor numel overflow"; return false;
                }
                nel *= static_cast<uint64_t>(d);
            }
            if (nel > (std::numeric_limits<size_t>::max() / tsz)) {
                err = "tensor byte size overflow"; return false;
            }
            ti.nbytes = static_cast<size_t>(nel) * tsz;
            infos.push_back(std::move(ti));
        }

        size_t align_sz = alignment;
        size_t data_start = (pos + align_sz - 1) & ~(align_sz - 1);
        if (data_start > len) { err = "truncated GGUF data alignment"; return false; }
        data_base = buf + data_start;
        data_size = len - data_start;

        for (auto& ti : infos) {
            if (ti.offset % 8 != 0 || ti.offset > data_size || ti.nbytes > data_size - ti.offset) {
                err = "tensor out of bounds: " + ti.name;
                return false;
            }
            ti.ptr = data_base + ti.offset;
            tensors[ti.name] = std::move(ti);
        }
        return true;
    }

    bool load_file(const std::string& path, std::string& err) {
        FILE* f = std::fopen(path.c_str(), "rb");
        if (!f) { err = "cannot open file: " + path; return false; }
        std::fseek(f, 0, SEEK_END);
        long sz = std::ftell(f);
        std::fseek(f, 0, SEEK_SET);
        if (sz <= 0) { std::fclose(f); err = "empty file"; return false; }
        if (!owned_buf.allocate(static_cast<size_t>(sz))) {
            std::fclose(f); err = "out of memory allocating GGUF buffer"; return false;
        }
        size_t got = std::fread(owned_buf.data(), 1, owned_buf.size(), f);
        std::fclose(f);
        if (got != owned_buf.size()) { err = "short read"; return false; }
        return parse(owned_buf.data(), owned_buf.size(), err);
    }

    bool load_buffer(const uint8_t* ptr, size_t len, std::string& err) {
        if (!owned_buf.assign(ptr, len)) { err = "out of memory allocating GGUF buffer"; return false; }
        return parse(owned_buf.data(), owned_buf.size(), err);
    }

    std::string get_str(const std::string& k, const std::string& def = "") const {
        auto it = kv_str.find(k);
        return it == kv_str.end() ? def : it->second;
    }
    uint32_t get_u32(const std::string& k, uint32_t def = 0) const {
        auto it = kv_u32.find(k);
        return it == kv_u32.end() ? def : it->second;
    }
    float get_f32(const std::string& k, float def = 0.0f) const {
        auto it = kv_f32.find(k);
        return it == kv_f32.end() ? def : it->second;
    }

    const TensorInfo* find(const std::string& name) const {
        auto it = tensors.find(name);
        return it == tensors.end() ? nullptr : &it->second;
    }
};

// ============================================================================
// Tensor views (zero-copy into owned_buf + precomputed row sums)
// ============================================================================
struct LinearI8 {
    const int8_t* w = nullptr;      // [N, K] row-major
    const float* b = nullptr;       // [N] (nullable)
    std::vector<int32_t> row_sum;   // [N] sum_k w[n, k]
    float scale = 1.0f;
    int N = 0;
    int K = 0;
    bool packed = false;            // w is interleaved, see pack()

    // The caller sizes its buffers from the file's hyperparameters, so the matrix must be exactly [n_out, n_in].
    bool load(GGUFFile& g, const std::string& prefix, int n_out, int n_in, bool require_bias, std::string& err) {
        const auto* tw = g.find(prefix + ".weight");
        const auto* ts = g.find(prefix + ".scale");
        if (!tw || tw->type != GGML_TYPE_I8 || tw->dims.size() != 2) {
            err = "missing/bad I8 weight: " + prefix + ".weight"; return false;
        }
        if (n_out <= 0 || n_in <= 0 || static_cast<int64_t>(tw->dims[0]) != n_in || static_cast<int64_t>(tw->dims[1]) != n_out) {
            err = "bad shape: " + prefix + ".weight"; return false;
        }
        if (!ts || ts->type != GGML_TYPE_F32 || ts->numel() < 1) {
            err = "missing/bad scale: " + prefix + ".scale"; return false;
        }
        K = static_cast<int>(tw->dims[0]);
        N = static_cast<int>(tw->dims[1]);
        w = reinterpret_cast<const int8_t*>(tw->ptr);
        std::memcpy(&scale, ts->ptr, sizeof(float));
        const auto* tb = g.find(prefix + ".bias");
        if (require_bias) {
            if (!tb || tb->type != GGML_TYPE_F32 || tb->numel() != N) {
                err = "missing/bad bias: " + prefix + ".bias"; return false;
            }
            b = reinterpret_cast<const float*>(tb->ptr);
        } else if (tb && tb->type == GGML_TYPE_F32 && tb->numel() == N) {
            b = reinterpret_cast<const float*>(tb->ptr);
        }
        row_sum.resize(N);
        for (int n = 0; n < N; ++n) {
            const int8_t* wr = w + static_cast<size_t>(n) * K;
            int32_t s = 0;
            for (int k = 0; k < K; ++k) s += static_cast<int32_t>(wr[k]);
            row_sum[n] = s;
        }
#if defined(SHROTA_PACKED_WEIGHTS)
        if (N % kPackLanes == 0 && K % 4 == 0) {
            if (!g.claim(prefix + ".weight")) { err = "weight used twice: " + prefix; return false; }
            pack(g.owned_buf.data() + (tw->ptr - g.owned_buf.data()));
        }
#endif
        return true;
    }

#if defined(SHROTA_PACKED_WEIGHTS)
    // Reorders [N, K] in place to strips of kPackLanes outputs, four consecutive inputs at a time:
    // [strip][k / 4][output in strip][k % 4]. Same bytes, no extra memory after loading.
    void pack(uint8_t* dst) {
        const std::vector<int8_t> src(w, w + static_cast<size_t>(N) * K);
        for (int n0 = 0; n0 < N; n0 += kPackLanes)
            for (int k = 0; k < K; k += 4)
                for (int c = 0; c < kPackLanes; ++c, dst += 4)
                    std::memcpy(dst, src.data() + static_cast<size_t>(n0 + c) * K + k, 4);
        packed = true;
    }
#endif
};

struct LinearF32 {
    const float* w = nullptr; // [N, K] row-major
    const float* b = nullptr; // [N] (nullable)
    int N = 0;
    int K = 0;

    bool load(const GGUFFile& g, const std::string& prefix, int n_out, int n_in, bool require_bias, std::string& err) {
        const auto* tw = g.find(prefix + ".weight");
        if (!tw || tw->type != GGML_TYPE_F32 || tw->dims.size() != 2) {
            err = "missing/bad F32 weight: " + prefix + ".weight"; return false;
        }
        if (n_out <= 0 || n_in <= 0 || static_cast<int64_t>(tw->dims[0]) != n_in || static_cast<int64_t>(tw->dims[1]) != n_out) {
            err = "bad shape: " + prefix + ".weight"; return false;
        }
        K = static_cast<int>(tw->dims[0]);
        N = static_cast<int>(tw->dims[1]);
        w = reinterpret_cast<const float*>(tw->ptr);
        const auto* tb = g.find(prefix + ".bias");
        if (require_bias) {
            if (!tb || tb->type != GGML_TYPE_F32 || tb->numel() != N) {
                err = "missing/bad bias: " + prefix + ".bias"; return false;
            }
            b = reinterpret_cast<const float*>(tb->ptr);
        } else if (tb && tb->type == GGML_TYPE_F32 && tb->numel() == N) {
            b = reinterpret_cast<const float*>(tb->ptr);
        }
        return true;
    }
};

struct LayerNormF32 {
    const float* w = nullptr;
    const float* b = nullptr;
    int D = 0;

    bool load(const GGUFFile& g, const std::string& prefix, int expected_d, std::string& err) {
        const auto* tw = g.find(prefix + ".weight");
        const auto* tb = g.find(prefix + ".bias");
        if (!tw || !tb || tw->type != GGML_TYPE_F32 || tb->type != GGML_TYPE_F32 ||
            tw->numel() != expected_d || tb->numel() != expected_d) {
            err = "missing/bad LayerNorm: " + prefix; return false;
        }
        w = reinterpret_cast<const float*>(tw->ptr);
        b = reinterpret_cast<const float*>(tb->ptr);
        D = expected_d;
        return true;
    }
};

// ============================================================================
// SIMD Reductions, FP32 Helpers, Softmax & LogSoftmax
// ============================================================================
#if defined(SHROTA_USE_AVX512)
inline int32_t hsum_epi32_512(__m512i v) { return _mm512_reduce_add_epi32(v); }
inline float hsum_ps_512(__m512 v) { return _mm512_reduce_add_ps(v); }
#endif
#if defined(SHROTA_USE_AVX2)
inline int32_t hsum_epi32_256(__m256i v) {
    __m128i s = _mm_add_epi32(_mm256_castsi256_si128(v), _mm256_extracti128_si256(v, 1));
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, _MM_SHUFFLE(2, 3, 0, 1)));
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, _MM_SHUFFLE(1, 0, 3, 2)));
    return _mm_cvtsi128_si32(s);
}
inline float hsum_ps_256(__m256 v) {
    __m128 s = _mm_add_ps(_mm256_castps256_ps128(v), _mm256_extractf128_ps(v, 1));
    s = _mm_add_ps(s, _mm_movehl_ps(s, s));
    s = _mm_add_ss(s, _mm_shuffle_ps(s, s, 1));
    return _mm_cvtss_f32(s);
}
#endif

inline void softmax_row(float* x, int n);

inline float dot_f32_any(const float* a, const float* b, int K) {
#if defined(SHROTA_USE_AVX512)
    __m512 acc = _mm512_setzero_ps();
    int k = 0;
    for (; k + 16 <= K; k += 16) acc = _mm512_fmadd_ps(_mm512_loadu_ps(a + k), _mm512_loadu_ps(b + k), acc);
    float s = hsum_ps_512(acc);
    for (; k < K; ++k) s += a[k] * b[k];
    return s;
#elif defined(SHROTA_USE_AVX2)
    __m256 acc = _mm256_setzero_ps();
    int k = 0;
    for (; k + 8 <= K; k += 8) acc = _mm256_fmadd_ps(_mm256_loadu_ps(a + k), _mm256_loadu_ps(b + k), acc);
    float s = hsum_ps_256(acc);
    for (; k < K; ++k) s += a[k] * b[k];
    return s;
#elif defined(SHROTA_USE_SIMD128)
    v128_t acc = wasm_f32x4_splat(0.0f);
    int k = 0;
    for (; k + 4 <= K; k += 4) acc = wasm_f32x4_add(acc, wasm_f32x4_mul(wasm_v128_load(a + k), wasm_v128_load(b + k)));
    float s = wasm_f32x4_extract_lane(acc, 0) + wasm_f32x4_extract_lane(acc, 1) +
              wasm_f32x4_extract_lane(acc, 2) + wasm_f32x4_extract_lane(acc, 3);
    for (; k < K; ++k) s += a[k] * b[k];
    return s;
#else
    float s = 0.0f;
    for (int k = 0; k < K; ++k) s += a[k] * b[k];
    return s;
#endif
}

// Lane i of the result is dot(w, [x[i], x[i + step], x[i + 2 * step], ...]) over K terms. dot_f32_any keeps FW partial
// sums and folds them; here each partial sum is a vector over i, folded in the same order.
SHROTA_INLINE fv dot_f32_lanes(const float* w, const float* x, size_t step, int K) {
    fv v[FW];
    unroll<FW>([&](auto j) SHROTA_LAMBDA { v[j] = fv_set1(0.0f); });
    int k = 0;
    for (; k + FW <= K; k += FW)
        unroll<FW>([&](auto j) SHROTA_LAMBDA { v[j] = fv_madd(fv_load(x + (k + j) * step), fv_set1(w[k + j]), v[j]); });
#if defined(SHROTA_USE_SIMD128)
    fv s = fv_add(fv_add(fv_add(v[0], v[1]), v[2]), v[3]);
#else
    if constexpr (FW > 8) unroll<8>([&](auto j) SHROTA_LAMBDA { v[j] = fv_add(v[j], v[(j + 8) % FW]); });
    if constexpr (FW > 4) unroll<4>([&](auto j) SHROTA_LAMBDA { v[j] = fv_add(v[j], v[(j + 4) % FW]); });
    if constexpr (FW > 1) {
        v[0] = fv_add(v[0], v[2 % FW]);
        v[1 % FW] = fv_add(v[1 % FW], v[3 % FW]);
        v[0] = fv_add(v[0], v[1 % FW]);
    }
    fv s = v[0];
#endif
    for (; k < K; ++k) s = fv_add(s, fv_mul(fv_load(x + k * step), fv_set1(w[k])));
    return s;
}

inline void axpy_f32_any(float* out, const float* v, float w, int K) {
#if defined(SHROTA_USE_AVX512)
    __m512 vw = _mm512_set1_ps(w);
    int k = 0;
    for (; k + 16 <= K; k += 16)
        _mm512_storeu_ps(out + k, _mm512_fmadd_ps(_mm512_loadu_ps(v + k), vw, _mm512_loadu_ps(out + k)));
    for (; k < K; ++k) out[k] += w * v[k];
#elif defined(SHROTA_USE_AVX2)
    __m256 vw = _mm256_set1_ps(w);
    int k = 0;
    for (; k + 8 <= K; k += 8)
        _mm256_storeu_ps(out + k, _mm256_fmadd_ps(_mm256_loadu_ps(v + k), vw, _mm256_loadu_ps(out + k)));
    for (; k < K; ++k) out[k] += w * v[k];
#elif defined(SHROTA_USE_SIMD128)
    v128_t vw = wasm_f32x4_splat(w);
    int k = 0;
    for (; k + 4 <= K; k += 4)
        wasm_v128_store(out + k, wasm_f32x4_add(wasm_v128_load(out + k), wasm_f32x4_mul(vw, wasm_v128_load(v + k))));
    for (; k < K; ++k) out[k] += w * v[k];
#else
    for (int k = 0; k < K; ++k) out[k] += w * v[k];
#endif
}

// out[i] = dot(q, rows[i]) for n contiguous rows of length K. Same operation order as dot_f32_any.
inline void dot_rows_f32(const float* q, const float* rows, int n, int K, float* out) {
    int i = 0;
#if defined(SHROTA_USE_SIMD128)
    if (K % 4 == 0) {
        for (; i + 4 <= n; i += 4) {
            const float* r0 = rows + static_cast<size_t>(i) * K;
            const float* r1 = r0 + K; const float* r2 = r1 + K; const float* r3 = r2 + K;
            v128_t a = wasm_f32x4_splat(0.0f), b = a, c = a, d = a;
            for (int k = 0; k < K; k += 4) {
                const v128_t vq = wasm_v128_load(q + k);
                a = wasm_f32x4_add(a, wasm_f32x4_mul(vq, wasm_v128_load(r0 + k)));
                b = wasm_f32x4_add(b, wasm_f32x4_mul(vq, wasm_v128_load(r1 + k)));
                c = wasm_f32x4_add(c, wasm_f32x4_mul(vq, wasm_v128_load(r2 + k)));
                d = wasm_f32x4_add(d, wasm_f32x4_mul(vq, wasm_v128_load(r3 + k)));
            }
            const v128_t ab0 = wasm_i32x4_shuffle(a, b, 0, 4, 1, 5), ab1 = wasm_i32x4_shuffle(a, b, 2, 6, 3, 7);
            const v128_t cd0 = wasm_i32x4_shuffle(c, d, 0, 4, 1, 5), cd1 = wasm_i32x4_shuffle(c, d, 2, 6, 3, 7);
            v128_t s = wasm_f32x4_add(wasm_i64x2_shuffle(ab0, cd0, 0, 2), wasm_i64x2_shuffle(ab0, cd0, 1, 3));
            s = wasm_f32x4_add(s, wasm_i64x2_shuffle(ab1, cd1, 0, 2));
            s = wasm_f32x4_add(s, wasm_i64x2_shuffle(ab1, cd1, 1, 3));
            wasm_v128_store(out + i, s);
        }
    }
#endif
    for (; i < n; ++i) out[i] = dot_f32_any(q, rows + static_cast<size_t>(i) * K, K);
}

// Largest depthwise kernel the engine accepts; bounds the padding buffer in the convolution module.
constexpr int kMaxConvKernel = 255;

// Attention keys of one head, laid out for scoring many queries. x86 stores strips of FW rows, [strip][K][FW], with
// the last one zero-padded, so FW rows are scored at once from contiguous memory. The 128-bit targets keep [n][K],
// which dot_rows_f32 already handles four rows at a time.
#if defined(SHROTA_USE_AVX2)
constexpr int kKeyStrip = FW;
#else
constexpr int kKeyStrip = 1;
#endif
inline size_t keys_size(int n, int K) { return static_cast<size_t>((n + kKeyStrip - 1) / kKeyStrip) * kKeyStrip * K; }

inline void pack_keys(const float* src, size_t src_stride, int n, int K, float* keys) {
    if (kKeyStrip == 1) {
        for (int i = 0; i < n; ++i)
            std::memcpy(keys + static_cast<size_t>(i) * K, src + static_cast<size_t>(i) * src_stride, static_cast<size_t>(K) * sizeof(float));
        return;
    }
    for (int i0 = 0; i0 < n; i0 += kKeyStrip)
        for (int k = 0; k < K; ++k)
            for (int j = 0; j < kKeyStrip; ++j)
                *keys++ = i0 + j < n ? src[static_cast<size_t>(i0 + j) * src_stride + k] : 0.0f;
}
// out[q][i] = dot(query q, key i) for nq queries.
inline void score_keys(const float* q, size_t q_stride, int nq, const float* keys, int n, int K, float* out, size_t out_stride) {
#if defined(SHROTA_USE_AVX2)
    for (int i = 0; i < n; i += FW, keys += static_cast<size_t>(FW) * K)
        for (int qi = 0; qi < nq; ++qi) {
            const fv v = dot_f32_lanes(q + qi * q_stride, keys, FW, K);
            float* o = out + qi * out_stride + i;
            if (i + FW <= n) { fv_store(o, v); continue; }
            float t[FW];
            fv_store(t, v);
            std::memcpy(o, t, static_cast<size_t>(n - i) * sizeof(float));
        }
#else
    for (int qi = 0; qi < nq; ++qi) dot_rows_f32(q + qi * q_stride, keys, n, K, out + qi * out_stride);
#endif
}

// out = sum_i w[i] * rows[i], accumulated in row order like repeated axpy_f32_any.
#if defined(SHROTA_USE_SIMD128)
inline void weighted_rows_f32(const float* w, const float* rows, int n, int K, float* out) {
    int k = 0;
    for (; k + 24 <= K; k += 24) {
        v128_t c0 = wasm_f32x4_splat(0.0f), c1 = c0, c2 = c0, c3 = c0, c4 = c0, c5 = c0;
        const float* r = rows + k;
        for (int i = 0; i < n; ++i, r += K) {
            const v128_t vw = wasm_v128_load32_splat(w + i);
            c0 = wasm_f32x4_add(c0, wasm_f32x4_mul(vw, wasm_v128_load(r)));
            c1 = wasm_f32x4_add(c1, wasm_f32x4_mul(vw, wasm_v128_load(r + 4)));
            c2 = wasm_f32x4_add(c2, wasm_f32x4_mul(vw, wasm_v128_load(r + 8)));
            c3 = wasm_f32x4_add(c3, wasm_f32x4_mul(vw, wasm_v128_load(r + 12)));
            c4 = wasm_f32x4_add(c4, wasm_f32x4_mul(vw, wasm_v128_load(r + 16)));
            c5 = wasm_f32x4_add(c5, wasm_f32x4_mul(vw, wasm_v128_load(r + 20)));
        }
        wasm_v128_store(out + k, c0); wasm_v128_store(out + k + 4, c1); wasm_v128_store(out + k + 8, c2);
        wasm_v128_store(out + k + 12, c3); wasm_v128_store(out + k + 16, c4); wasm_v128_store(out + k + 20, c5);
    }
    for (; k < K; ++k) {
        float v = 0.0f;
        for (int i = 0; i < n; ++i) v += w[i] * rows[static_cast<size_t>(i) * K + k];
        out[k] = v;
    }
}
#else
// Columns k .. k + NB * FW - 1 for NQ weight vectors that share the row loads.
template <int NQ, int NB>
SHROTA_NOINLINE void weighted_block(const float* w, size_t w_stride, const float* rows, int n, int K, float* out, size_t out_stride) {
    fv c[NQ][NB];
    unroll<NQ>([&](auto q) SHROTA_LAMBDA { unroll<NB>([&](auto j) SHROTA_LAMBDA { c[q][j] = fv_set1(0.0f); }); });
    for (int i = 0; i < n; ++i, rows += K) {
        fv r[NB];
        unroll<NB>([&](auto j) SHROTA_LAMBDA { r[j] = fv_load(rows + j * FW); });
        unroll<NQ>([&](auto q) SHROTA_LAMBDA {
            const fv vw = fv_set1(w[q * w_stride + i]);
            unroll<NB>([&](auto j) SHROTA_LAMBDA { c[q][j] = fv_madd(r[j], vw, c[q][j]); });
        });
    }
    unroll<NQ>([&](auto q) SHROTA_LAMBDA { unroll<NB>([&](auto j) SHROTA_LAMBDA { fv_store(out + q * out_stride + j * FW, c[q][j]); }); });
}
template <int NQ>
inline void weighted_rows_n(const float* w, size_t w_stride, const float* rows, int n, int K, float* out, size_t out_stride) {
    constexpr int NB = FW == 16 ? 4 : 2;
    int k = 0;
    for (; k + NB * FW <= K; k += NB * FW) weighted_block<NQ, NB>(w, w_stride, rows + k, n, K, out + k, out_stride);
    for (; k + FW <= K; k += FW) weighted_block<NQ, 1>(w, w_stride, rows + k, n, K, out + k, out_stride);
#if defined(SHROTA_USE_AVX512)
    for (; k + 8 <= K; k += 8) {
        __m256 c[NQ];
        unroll<NQ>([&](auto q) SHROTA_LAMBDA { c[q] = _mm256_setzero_ps(); });
        const float* r = rows + k;
        for (int i = 0; i < n; ++i, r += K) {
            const __m256 vr = _mm256_loadu_ps(r);
            unroll<NQ>([&](auto q) SHROTA_LAMBDA { c[q] = _mm256_add_ps(c[q], _mm256_mul_ps(vr, _mm256_set1_ps(w[q * w_stride + i]))); });
        }
        unroll<NQ>([&](auto q) SHROTA_LAMBDA { _mm256_storeu_ps(out + q * out_stride + k, c[q]); });
    }
#endif
    for (; k < K; ++k)
        for (int q = 0; q < NQ; ++q) {
            float v = 0.0f;
            for (int i = 0; i < n; ++i) v += w[q * w_stride + i] * rows[static_cast<size_t>(i) * K + k];
            out[q * out_stride + k] = v;
        }
}
inline void weighted_rows_f32(const float* w, const float* rows, int n, int K, float* out) {
    weighted_rows_n<1>(w, 0, rows, n, K, out, 0);
}
#endif

// Attention for one head: each of nq queries scores the n packed keys, and the softmax weights the value rows.
// `scores` needs kQueryTile * n floats.
constexpr int kQueryTile = 6;
inline void attend(const float* q, size_t q_stride, int nq, const float* keys, const float* values, int n, int K,
                   float scale, float* scores, float* out, size_t out_stride) {
    for (int q0 = 0; q0 < nq; q0 += kQueryTile) {
        const int m = std::min(kQueryTile, nq - q0);
        score_keys(q + q0 * q_stride, q_stride, m, keys, n, K, scores, static_cast<size_t>(n));
        for (int i = 0; i < m; ++i) {
            float* row = scores + static_cast<size_t>(i) * n;
            for (int k = 0; k < n; ++k) row[k] *= scale;
            softmax_row(row, n);
        }
#if !defined(SHROTA_USE_SIMD128)
        if (m == kQueryTile) {
            weighted_rows_n<kQueryTile>(scores, static_cast<size_t>(n), values, n, K, out + q0 * out_stride, out_stride);
            continue;
        }
#endif
        for (int i = 0; i < m; ++i)
            weighted_rows_f32(scores + static_cast<size_t>(i) * n, values, n, K, out + (q0 + i) * out_stride);
    }
}

inline void sgemm_f32_nt(
    const float* A, int M, int K,
    const float* B, int N, const float* bias,
    float* C, ThreadPool& pool, bool accum = false)
{
    const int n_blocks = (N + 3) / 4;
    pool.parallel_for(n_blocks, static_cast<int64_t>(M) * N * K, [&](int nb) {
        const int n0 = nb * 4;
        const int n_valid = std::min(4, N - n0);
        int m = 0;
#if defined(SHROTA_USE_AVX512)
        if (n_valid == 4) {
            for (; m + 4 <= M; m += 4) {
                __m512 c00=_mm512_setzero_ps(), c01=_mm512_setzero_ps(), c02=_mm512_setzero_ps(), c03=_mm512_setzero_ps();
                __m512 c10=_mm512_setzero_ps(), c11=_mm512_setzero_ps(), c12=_mm512_setzero_ps(), c13=_mm512_setzero_ps();
                __m512 c20=_mm512_setzero_ps(), c21=_mm512_setzero_ps(), c22=_mm512_setzero_ps(), c23=_mm512_setzero_ps();
                __m512 c30=_mm512_setzero_ps(), c31=_mm512_setzero_ps(), c32=_mm512_setzero_ps(), c33=_mm512_setzero_ps();
                const float* a0 = A + static_cast<size_t>(m) * K;
                const float* a1 = a0 + K; const float* a2 = a1 + K; const float* a3 = a2 + K;
                const float* b0 = B + static_cast<size_t>(n0) * K;
                const float* b1 = b0 + K; const float* b2 = b1 + K; const float* b3 = b2 + K;
                int k = 0;
                for (; k + 16 <= K; k += 16) {
                    __m512 va0=_mm512_loadu_ps(a0+k), va1=_mm512_loadu_ps(a1+k), va2=_mm512_loadu_ps(a2+k), va3=_mm512_loadu_ps(a3+k);
                    __m512 vb0=_mm512_loadu_ps(b0+k);
                    c00=_mm512_fmadd_ps(va0,vb0,c00); c10=_mm512_fmadd_ps(va1,vb0,c10); c20=_mm512_fmadd_ps(va2,vb0,c20); c30=_mm512_fmadd_ps(va3,vb0,c30);
                    __m512 vb1=_mm512_loadu_ps(b1+k);
                    c01=_mm512_fmadd_ps(va0,vb1,c01); c11=_mm512_fmadd_ps(va1,vb1,c11); c21=_mm512_fmadd_ps(va2,vb1,c21); c31=_mm512_fmadd_ps(va3,vb1,c31);
                    __m512 vb2=_mm512_loadu_ps(b2+k);
                    c02=_mm512_fmadd_ps(va0,vb2,c02); c12=_mm512_fmadd_ps(va1,vb2,c12); c22=_mm512_fmadd_ps(va2,vb2,c22); c32=_mm512_fmadd_ps(va3,vb2,c32);
                    __m512 vb3=_mm512_loadu_ps(b3+k);
                    c03=_mm512_fmadd_ps(va0,vb3,c03); c13=_mm512_fmadd_ps(va1,vb3,c13); c23=_mm512_fmadd_ps(va2,vb3,c23); c33=_mm512_fmadd_ps(va3,vb3,c33);
                }
                __m512 cs[4][4]={{c00,c01,c02,c03},{c10,c11,c12,c13},{c20,c21,c22,c23},{c30,c31,c32,c33}};
                const float* as[4]={a0,a1,a2,a3}; const float* bs[4]={b0,b1,b2,b3};
                for (int r = 0; r < 4; ++r) {
                    float* cr = C + static_cast<size_t>(m + r) * N + n0;
                    for (int c = 0; c < 4; ++c) {
                        float v = hsum_ps_512(cs[r][c]);
                        for (int kk = k; kk < K; ++kk) v += as[r][kk] * bs[c][kk];
                        if (bias) v += bias[n0 + c];
                        if (accum) cr[c] += v; else cr[c] = v;
                    }
                }
            }
        }
#elif defined(SHROTA_USE_AVX2)
        if (n_valid == 4) {
            for (; m + 4 <= M; m += 4) {
                __m256 c00=_mm256_setzero_ps(), c01=_mm256_setzero_ps(), c02=_mm256_setzero_ps(), c03=_mm256_setzero_ps();
                __m256 c10=_mm256_setzero_ps(), c11=_mm256_setzero_ps(), c12=_mm256_setzero_ps(), c13=_mm256_setzero_ps();
                __m256 c20=_mm256_setzero_ps(), c21=_mm256_setzero_ps(), c22=_mm256_setzero_ps(), c23=_mm256_setzero_ps();
                __m256 c30=_mm256_setzero_ps(), c31=_mm256_setzero_ps(), c32=_mm256_setzero_ps(), c33=_mm256_setzero_ps();
                const float* a0 = A + static_cast<size_t>(m) * K;
                const float* a1 = a0 + K; const float* a2 = a1 + K; const float* a3 = a2 + K;
                const float* b0 = B + static_cast<size_t>(n0) * K;
                const float* b1 = b0 + K; const float* b2 = b1 + K; const float* b3 = b2 + K;
                int k = 0;
                for (; k + 8 <= K; k += 8) {
                    __m256 va0=_mm256_loadu_ps(a0+k), va1=_mm256_loadu_ps(a1+k), va2=_mm256_loadu_ps(a2+k), va3=_mm256_loadu_ps(a3+k);
                    __m256 vb0=_mm256_loadu_ps(b0+k);
                    c00=_mm256_fmadd_ps(va0,vb0,c00); c10=_mm256_fmadd_ps(va1,vb0,c10); c20=_mm256_fmadd_ps(va2,vb0,c20); c30=_mm256_fmadd_ps(va3,vb0,c30);
                    __m256 vb1=_mm256_loadu_ps(b1+k);
                    c01=_mm256_fmadd_ps(va0,vb1,c01); c11=_mm256_fmadd_ps(va1,vb1,c11); c21=_mm256_fmadd_ps(va2,vb1,c21); c31=_mm256_fmadd_ps(va3,vb1,c31);
                    __m256 vb2=_mm256_loadu_ps(b2+k);
                    c02=_mm256_fmadd_ps(va0,vb2,c02); c12=_mm256_fmadd_ps(va1,vb2,c12); c22=_mm256_fmadd_ps(va2,vb2,c22); c32=_mm256_fmadd_ps(va3,vb2,c32);
                    __m256 vb3=_mm256_loadu_ps(b3+k);
                    c03=_mm256_fmadd_ps(va0,vb3,c03); c13=_mm256_fmadd_ps(va1,vb3,c13); c23=_mm256_fmadd_ps(va2,vb3,c23); c33=_mm256_fmadd_ps(va3,vb3,c33);
                }
                __m256 cs[4][4]={{c00,c01,c02,c03},{c10,c11,c12,c13},{c20,c21,c22,c23},{c30,c31,c32,c33}};
                const float* as[4]={a0,a1,a2,a3}; const float* bs[4]={b0,b1,b2,b3};
                for (int r = 0; r < 4; ++r) {
                    float* cr = C + static_cast<size_t>(m + r) * N + n0;
                    for (int c = 0; c < 4; ++c) {
                        float v = hsum_ps_256(cs[r][c]);
                        for (int kk = k; kk < K; ++kk) v += as[r][kk] * bs[c][kk];
                        if (bias) v += bias[n0 + c];
                        if (accum) cr[c] += v; else cr[c] = v;
                    }
                }
            }
        }
#elif defined(SHROTA_USE_SIMD128)
        if (n_valid == 4) {
            for (; m + 2 <= M; m += 2) {
                v128_t c00=wasm_f32x4_splat(0), c01=wasm_f32x4_splat(0), c02=wasm_f32x4_splat(0), c03=wasm_f32x4_splat(0);
                v128_t c10=wasm_f32x4_splat(0), c11=wasm_f32x4_splat(0), c12=wasm_f32x4_splat(0), c13=wasm_f32x4_splat(0);
                const float* a0 = A + static_cast<size_t>(m) * K;
                const float* a1 = a0 + K;
                const float* b0 = B + static_cast<size_t>(n0) * K;
                const float* b1 = b0 + K; const float* b2 = b1 + K; const float* b3 = b2 + K;
                int k = 0;
                for (; k + 4 <= K; k += 4) {
                    v128_t va0=wasm_v128_load(a0+k), va1=wasm_v128_load(a1+k);
                    v128_t vb0=wasm_v128_load(b0+k);
                    c00=wasm_f32x4_add(c00,wasm_f32x4_mul(va0,vb0)); c10=wasm_f32x4_add(c10,wasm_f32x4_mul(va1,vb0));
                    v128_t vb1=wasm_v128_load(b1+k);
                    c01=wasm_f32x4_add(c01,wasm_f32x4_mul(va0,vb1)); c11=wasm_f32x4_add(c11,wasm_f32x4_mul(va1,vb1));
                    v128_t vb2=wasm_v128_load(b2+k);
                    c02=wasm_f32x4_add(c02,wasm_f32x4_mul(va0,vb2)); c12=wasm_f32x4_add(c12,wasm_f32x4_mul(va1,vb2));
                    v128_t vb3=wasm_v128_load(b3+k);
                    c03=wasm_f32x4_add(c03,wasm_f32x4_mul(va0,vb3)); c13=wasm_f32x4_add(c13,wasm_f32x4_mul(va1,vb3));
                }
                v128_t cs[2][4]={{c00,c01,c02,c03},{c10,c11,c12,c13}};
                const float* as[2]={a0,a1}; const float* bs[4]={b0,b1,b2,b3};
                for (int r = 0; r < 2; ++r) {
                    float* cr = C + static_cast<size_t>(m + r) * N + n0;
                    for (int c = 0; c < 4; ++c) {
                        float v = wasm_f32x4_extract_lane(cs[r][c],0) + wasm_f32x4_extract_lane(cs[r][c],1) +
                                  wasm_f32x4_extract_lane(cs[r][c],2) + wasm_f32x4_extract_lane(cs[r][c],3);
                        for (int kk = k; kk < K; ++kk) v += as[r][kk] * bs[c][kk];
                        if (bias) v += bias[n0 + c];
                        if (accum) cr[c] += v; else cr[c] = v;
                    }
                }
            }
        }
#endif
        for (; m < M; ++m) {
            const float* ar = A + static_cast<size_t>(m) * K;
            float* cr = C + static_cast<size_t>(m) * N + n0;
            for (int c = 0; c < n_valid; ++c) {
                float v = dot_f32_any(ar, B + static_cast<size_t>(n0 + c) * K, K) + (bias ? bias[n0 + c] : 0.0f);
                if (accum) cr[c] += v; else cr[c] = v;
            }
        }
    });
}

inline void linear_f32_gemm(
    const float* x, int M, const LinearF32& lin, float* y, ThreadPool& pool, bool accum = false)
{
    sgemm_f32_nt(x, M, lin.K, lin.w, lin.N, lin.b, y, pool, accum);
}

inline void layernorm_row(const float* x, const float* w, const float* b, float* y, int D, float eps) {
    float sum = 0.0f;
#if defined(SHROTA_USE_AVX512)
    __m512 vs = _mm512_setzero_ps();
    int i = 0;
    for (; i + 16 <= D; i += 16) vs = _mm512_add_ps(vs, _mm512_loadu_ps(x + i));
    sum = hsum_ps_512(vs);
    for (; i < D; ++i) sum += x[i];
#elif defined(SHROTA_USE_AVX2)
    __m256 vs = _mm256_setzero_ps();
    int i = 0;
    for (; i + 8 <= D; i += 8) vs = _mm256_add_ps(vs, _mm256_loadu_ps(x + i));
    sum = hsum_ps_256(vs);
    for (; i < D; ++i) sum += x[i];
#elif defined(SHROTA_USE_SIMD128)
    v128_t vs = wasm_f32x4_splat(0.0f);
    int i = 0;
    for (; i + 4 <= D; i += 4) vs = wasm_f32x4_add(vs, wasm_v128_load(x + i));
    sum = wasm_f32x4_extract_lane(vs, 0) + wasm_f32x4_extract_lane(vs, 1) +
          wasm_f32x4_extract_lane(vs, 2) + wasm_f32x4_extract_lane(vs, 3);
    for (; i < D; ++i) sum += x[i];
#else
    for (int i = 0; i < D; ++i) sum += x[i];
#endif
    float mean = sum / static_cast<float>(D);

    float var = 0.0f;
#if defined(SHROTA_USE_AVX512)
    __m512 vm = _mm512_set1_ps(mean);
    __m512 vv = _mm512_setzero_ps();
    i = 0;
    for (; i + 16 <= D; i += 16) {
        __m512 d = _mm512_sub_ps(_mm512_loadu_ps(x + i), vm);
        vv = _mm512_fmadd_ps(d, d, vv);
    }
    var = hsum_ps_512(vv);
    for (; i < D; ++i) { float d = x[i] - mean; var += d * d; }
#elif defined(SHROTA_USE_AVX2)
    __m256 vm = _mm256_set1_ps(mean);
    __m256 vv = _mm256_setzero_ps();
    i = 0;
    for (; i + 8 <= D; i += 8) {
        __m256 d = _mm256_sub_ps(_mm256_loadu_ps(x + i), vm);
        vv = _mm256_fmadd_ps(d, d, vv);
    }
    var = hsum_ps_256(vv);
    for (; i < D; ++i) { float d = x[i] - mean; var += d * d; }
#elif defined(SHROTA_USE_SIMD128)
    v128_t vm = wasm_f32x4_splat(mean);
    v128_t vv = wasm_f32x4_splat(0.0f);
    i = 0;
    for (; i + 4 <= D; i += 4) {
        v128_t d = wasm_f32x4_sub(wasm_v128_load(x + i), vm);
        vv = wasm_f32x4_add(vv, wasm_f32x4_mul(d, d));
    }
    var = wasm_f32x4_extract_lane(vv, 0) + wasm_f32x4_extract_lane(vv, 1) +
          wasm_f32x4_extract_lane(vv, 2) + wasm_f32x4_extract_lane(vv, 3);
    for (; i < D; ++i) { float d = x[i] - mean; var += d * d; }
#else
    for (int i = 0; i < D; ++i) { float d = x[i] - mean; var += d * d; }
#endif
    float inv_std = 1.0f / std::sqrt(var / static_cast<float>(D) + eps);

#if defined(SHROTA_USE_AVX512)
    __m512 vi = _mm512_set1_ps(inv_std);
    i = 0;
    for (; i + 16 <= D; i += 16) {
        __m512 n = _mm512_mul_ps(_mm512_sub_ps(_mm512_loadu_ps(x + i), vm), vi);
        _mm512_storeu_ps(y + i, _mm512_fmadd_ps(n, _mm512_loadu_ps(w + i), _mm512_loadu_ps(b + i)));
    }
    for (; i < D; ++i) y[i] = (x[i] - mean) * inv_std * w[i] + b[i];
#elif defined(SHROTA_USE_AVX2)
    __m256 vi = _mm256_set1_ps(inv_std);
    i = 0;
    for (; i + 8 <= D; i += 8) {
        __m256 n = _mm256_mul_ps(_mm256_sub_ps(_mm256_loadu_ps(x + i), vm), vi);
        _mm256_storeu_ps(y + i, _mm256_fmadd_ps(n, _mm256_loadu_ps(w + i), _mm256_loadu_ps(b + i)));
    }
    for (; i < D; ++i) y[i] = (x[i] - mean) * inv_std * w[i] + b[i];
#elif defined(SHROTA_USE_SIMD128)
    v128_t vi = wasm_f32x4_splat(inv_std);
    i = 0;
    for (; i + 4 <= D; i += 4) {
        v128_t n = wasm_f32x4_mul(wasm_f32x4_sub(wasm_v128_load(x + i), vm), vi);
        wasm_v128_store(y + i, wasm_f32x4_add(wasm_f32x4_mul(n, wasm_v128_load(w + i)), wasm_v128_load(b + i)));
    }
    for (; i < D; ++i) y[i] = (x[i] - mean) * inv_std * w[i] + b[i];
#else
    for (int i = 0; i < D; ++i) y[i] = (x[i] - mean) * inv_std * w[i] + b[i];
#endif
}

inline void layernorm(const float* x, const LayerNormF32& ln, float* y, int M, float eps, ThreadPool& pool) {
    if (pool.num_threads() > 1) {
        pool.parallel_for(M, static_cast<int64_t>(M) * ln.D * 4, [&](int m) {
            layernorm_row(x + static_cast<size_t>(m) * ln.D, ln.w, ln.b,
                          y + static_cast<size_t>(m) * ln.D, ln.D, eps);
        });
    } else {
        for (int m = 0; m < M; ++m) {
            layernorm_row(x + static_cast<size_t>(m) * ln.D, ln.w, ln.b,
                          y + static_cast<size_t>(m) * ln.D, ln.D, eps);
        }
    }
}

inline void softmax_row(float* x, int n) {
    float mx = x[0];
    int i = 1;
#if defined(SHROTA_USE_AVX512)
    __m512 vm = _mm512_set1_ps(mx);
    int k = 0;
    for (; k + 16 <= n; k += 16) vm = _mm512_max_ps(vm, _mm512_loadu_ps(x + k));
    mx = _mm512_reduce_max_ps(vm);
    for (; k < n; ++k) if (x[k] > mx) mx = x[k];
    vm = _mm512_set1_ps(mx);
    __m512 vs = _mm512_setzero_ps();
    i = 0;
    for (; i + 16 <= n; i += 16) {
        __m512 e = fast_exp_avx512(_mm512_sub_ps(_mm512_loadu_ps(x + i), vm));
        _mm512_storeu_ps(x + i, e);
        vs = _mm512_add_ps(vs, e);
    }
    float sum = hsum_ps_512(vs);
    for (; i < n; ++i) { float e = fast_exp_f32(x[i] - mx); x[i] = e; sum += e; }
    float inv = sum > 0.0f ? (1.0f / sum) : 0.0f;
    __m512 vi = _mm512_set1_ps(inv);
    i = 0;
    for (; i + 16 <= n; i += 16) _mm512_storeu_ps(x + i, _mm512_mul_ps(_mm512_loadu_ps(x + i), vi));
    for (; i < n; ++i) x[i] *= inv;
#elif defined(SHROTA_USE_AVX2)
    __m256 vm = _mm256_set1_ps(mx);
    int k = 0;
    for (; k + 8 <= n; k += 8) vm = _mm256_max_ps(vm, _mm256_loadu_ps(x + k));
    __m128 m4 = _mm_max_ps(_mm256_castps256_ps128(vm), _mm256_extractf128_ps(vm, 1));
    m4 = _mm_max_ps(m4, _mm_movehl_ps(m4, m4)); m4 = _mm_max_ss(m4, _mm_shuffle_ps(m4, m4, 1));
    mx = _mm_cvtss_f32(m4);
    for (; k < n; ++k) if (x[k] > mx) mx = x[k];
    vm = _mm256_set1_ps(mx);
    __m256 vs = _mm256_setzero_ps();
    i = 0;
    for (; i + 8 <= n; i += 8) {
        __m256 e = fast_exp_avx2(_mm256_sub_ps(_mm256_loadu_ps(x + i), vm));
        _mm256_storeu_ps(x + i, e);
        vs = _mm256_add_ps(vs, e);
    }
    float sum = hsum_ps_256(vs);
    for (; i < n; ++i) { float e = fast_exp_f32(x[i] - mx); x[i] = e; sum += e; }
    float inv = sum > 0.0f ? (1.0f / sum) : 0.0f;
    __m256 vi = _mm256_set1_ps(inv);
    i = 0;
    for (; i + 8 <= n; i += 8) _mm256_storeu_ps(x + i, _mm256_mul_ps(_mm256_loadu_ps(x + i), vi));
    for (; i < n; ++i) x[i] *= inv;
#elif defined(SHROTA_USE_SIMD128)
    v128_t vm = wasm_f32x4_splat(mx);
    for (i = 0; i + 4 <= n; i += 4) vm = wasm_f32x4_max(vm, wasm_v128_load(x + i));
    mx = std::max({wasm_f32x4_extract_lane(vm, 0), wasm_f32x4_extract_lane(vm, 1),
                   wasm_f32x4_extract_lane(vm, 2), wasm_f32x4_extract_lane(vm, 3)});
    for (; i < n; ++i) if (x[i] > mx) mx = x[i];
    vm = wasm_f32x4_splat(mx);
    v128_t vs = wasm_f32x4_splat(0.0f);
    i = 0;
    for (; i + 4 <= n; i += 4) {
        v128_t e = fast_exp_wasm(wasm_f32x4_sub(wasm_v128_load(x + i), vm));
        wasm_v128_store(x + i, e);
        vs = wasm_f32x4_add(vs, e);
    }
    float sum = wasm_f32x4_extract_lane(vs,0) + wasm_f32x4_extract_lane(vs,1) +
                wasm_f32x4_extract_lane(vs,2) + wasm_f32x4_extract_lane(vs,3);
    for (; i < n; ++i) { float e = fast_exp_f32(x[i] - mx); x[i] = e; sum += e; }
    float inv = sum > 0.0f ? (1.0f / sum) : 0.0f;
    v128_t vi = wasm_f32x4_splat(inv);
    i = 0;
    for (; i + 4 <= n; i += 4) wasm_v128_store(x + i, wasm_f32x4_mul(wasm_v128_load(x + i), vi));
    for (; i < n; ++i) x[i] *= inv;
#else
    for (; i < n; ++i) if (x[i] > mx) mx = x[i];
    float sum = 0.0f;
    for (i = 0; i < n; ++i) { float e = fast_exp_f32(x[i] - mx); x[i] = e; sum += e; }
    float inv = sum > 0.0f ? (1.0f / sum) : 0.0f;
    for (i = 0; i < n; ++i) x[i] *= inv;
#endif
}

inline void log_softmax_row(const float* x, float* y, int n) {
    float mx = x[0];
    for (int i = 1; i < n; ++i) if (x[i] > mx) mx = x[i];
    double sum = 0.0;
    for (int i = 0; i < n; ++i) sum += std::exp(static_cast<double>(x[i] - mx));
    float lse = mx + static_cast<float>(std::log(sum));
    for (int i = 0; i < n; ++i) y[i] = x[i] - lse;
}

// ============================================================================
// SIMD DynamicQuantizeLinear (matching ONNX Runtime MlasQuantizeLinear) +
// Zero-Saturation, Zero-Spill MatMulInteger (u8 × i8 -> int32)
// ============================================================================
inline void dynamic_quantize_u8(const float* x, int n, uint8_t* q, float& out_scale, int32_t& out_zp) {
    float min_v = 0.0f;
    float max_v = 0.0f;
#if defined(SHROTA_USE_AVX512)
    __m512 vmin = _mm512_setzero_ps(), vmax = _mm512_setzero_ps();
    int i = 0;
    for (; i + 16 <= n; i += 16) {
        __m512 v = _mm512_loadu_ps(x + i);
        vmin = _mm512_min_ps(vmin, v);
        vmax = _mm512_max_ps(vmax, v);
    }
    min_v = _mm512_reduce_min_ps(vmin);
    max_v = _mm512_reduce_max_ps(vmax);
    for (; i < n; ++i) {
        if (x[i] < min_v) min_v = x[i];
        if (x[i] > max_v) max_v = x[i];
    }
#elif defined(SHROTA_USE_AVX2)
    __m256 vmin = _mm256_setzero_ps(), vmax = _mm256_setzero_ps();
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        __m256 v = _mm256_loadu_ps(x + i);
        vmin = _mm256_min_ps(vmin, v);
        vmax = _mm256_max_ps(vmax, v);
    }
    __m128 mn = _mm_min_ps(_mm256_castps256_ps128(vmin), _mm256_extractf128_ps(vmin, 1));
    mn = _mm_min_ps(mn, _mm_movehl_ps(mn, mn)); mn = _mm_min_ss(mn, _mm_shuffle_ps(mn, mn, 1));
    min_v = _mm_cvtss_f32(mn);
    __m128 mx = _mm_max_ps(_mm256_castps256_ps128(vmax), _mm256_extractf128_ps(vmax, 1));
    mx = _mm_max_ps(mx, _mm_movehl_ps(mx, mx)); mx = _mm_max_ss(mx, _mm_shuffle_ps(mx, mx, 1));
    max_v = _mm_cvtss_f32(mx);
    for (; i < n; ++i) {
        if (x[i] < min_v) min_v = x[i];
        if (x[i] > max_v) max_v = x[i];
    }
#elif defined(SHROTA_USE_SIMD128)
    v128_t vmin = wasm_f32x4_splat(0.0f), vmax = wasm_f32x4_splat(0.0f);
    int i = 0;
    for (; i + 4 <= n; i += 4) {
        v128_t v = wasm_v128_load(x + i);
        vmin = wasm_f32x4_min(vmin, v);
        vmax = wasm_f32x4_max(vmax, v);
    }
    min_v = std::min({wasm_f32x4_extract_lane(vmin,0), wasm_f32x4_extract_lane(vmin,1),
                      wasm_f32x4_extract_lane(vmin,2), wasm_f32x4_extract_lane(vmin,3)});
    max_v = std::max({wasm_f32x4_extract_lane(vmax,0), wasm_f32x4_extract_lane(vmax,1),
                      wasm_f32x4_extract_lane(vmax,2), wasm_f32x4_extract_lane(vmax,3)});
    for (; i < n; ++i) {
        if (x[i] < min_v) min_v = x[i];
        if (x[i] > max_v) max_v = x[i];
    }
#else
    for (int i = 0; i < n; ++i) {
        if (x[i] < min_v) min_v = x[i];
        if (x[i] > max_v) max_v = x[i];
    }
#endif
    float scale = (max_v - min_v) / 255.0f;
    out_scale = scale;
    if (scale == 0.0f) {
        out_zp = 0;
        std::memset(q, 0, static_cast<size_t>(n));
        return;
    }
    float inv_scale = 1.0f / scale;
    int32_t zp = static_cast<int32_t>(std::nearbyintf(-min_v * inv_scale));
    if (zp < 0) zp = 0; else if (zp > 255) zp = 255;
    out_zp = zp;

    int j = 0;
#if defined(SHROTA_USE_AVX512)
    const __m512 vi = _mm512_set1_ps(inv_scale);
    const __m512i vzp = _mm512_set1_epi32(zp);
    const __m512i vzero = _mm512_setzero_si512();
    const __m512i v255 = _mm512_set1_epi32(255);
    for (; j + 16 <= n; j += 16) {
        __m512i qi = _mm512_add_epi32(_mm512_cvtps_epi32(_mm512_mul_ps(_mm512_loadu_ps(x + j), vi)), vzp);
        qi = _mm512_min_epi32(v255, _mm512_max_epi32(vzero, qi));
        _mm_storeu_si128(reinterpret_cast<__m128i*>(q + j), _mm512_cvtusepi32_epi8(qi));
    }
#elif defined(SHROTA_USE_AVX2)
    const __m256 vi = _mm256_set1_ps(inv_scale);
    const __m256i vzp = _mm256_set1_epi32(zp);
    const __m256i vzero = _mm256_setzero_si256();
    const __m256i v255 = _mm256_set1_epi32(255);
    for (; j + 16 <= n; j += 16) {
        __m256i q0 = _mm256_add_epi32(_mm256_cvtps_epi32(_mm256_mul_ps(_mm256_loadu_ps(x + j), vi)), vzp);
        __m256i q1 = _mm256_add_epi32(_mm256_cvtps_epi32(_mm256_mul_ps(_mm256_loadu_ps(x + j + 8), vi)), vzp);
        q0 = _mm256_min_epi32(v255, _mm256_max_epi32(vzero, q0));
        q1 = _mm256_min_epi32(v255, _mm256_max_epi32(vzero, q1));
        __m256i p16 = _mm256_permute4x64_epi64(_mm256_packus_epi32(q0, q1), _MM_SHUFFLE(3, 1, 2, 0));
        __m128i p8 = _mm_packus_epi16(_mm256_castsi256_si128(p16), _mm256_extracti128_si256(p16, 1));
        _mm_storeu_si128(reinterpret_cast<__m128i*>(q + j), p8);
    }
#elif defined(SHROTA_USE_SIMD128)
    const v128_t vi = wasm_f32x4_splat(inv_scale);
    const v128_t vzp = wasm_i32x4_splat(zp);
    const v128_t vzero = wasm_i32x4_splat(0);
    const v128_t v255 = wasm_i32x4_splat(255);
    for (; j + 16 <= n; j += 16) {
        v128_t q0 = wasm_i32x4_min(v255, wasm_i32x4_max(vzero, wasm_i32x4_add(wasm_i32x4_trunc_sat_f32x4(wasm_f32x4_nearest(wasm_f32x4_mul(wasm_v128_load(x + j), vi))), vzp)));
        v128_t q1 = wasm_i32x4_min(v255, wasm_i32x4_max(vzero, wasm_i32x4_add(wasm_i32x4_trunc_sat_f32x4(wasm_f32x4_nearest(wasm_f32x4_mul(wasm_v128_load(x + j + 4), vi))), vzp)));
        v128_t q2 = wasm_i32x4_min(v255, wasm_i32x4_max(vzero, wasm_i32x4_add(wasm_i32x4_trunc_sat_f32x4(wasm_f32x4_nearest(wasm_f32x4_mul(wasm_v128_load(x + j + 8), vi))), vzp)));
        v128_t q3 = wasm_i32x4_min(v255, wasm_i32x4_max(vzero, wasm_i32x4_add(wasm_i32x4_trunc_sat_f32x4(wasm_f32x4_nearest(wasm_f32x4_mul(wasm_v128_load(x + j + 12), vi))), vzp)));
        v128_t p0 = wasm_u16x8_narrow_i32x4(q0, q1);
        v128_t p1 = wasm_u16x8_narrow_i32x4(q2, q3);
        wasm_v128_store(q + j, wasm_u8x16_narrow_i16x8(p0, p1));
    }
#endif
    for (; j < n; ++j) {
        int32_t v = static_cast<int32_t>(std::nearbyintf(x[j] * inv_scale)) + zp;
        if (v < 0) v = 0; else if (v > 255) v = 255;
        q[j] = static_cast<uint8_t>(v);
    }
}

// Exact u8 x i8 dot products. One kernel for every native target; DotOps holds the per-target instructions.
// ARM has signed products only, so there linear_i8_gemm takes kActBias off the activations and the zero point.
// No target saturates, so all of them return the same int32 sums.
#if !defined(SHROTA_USE_WASM)
#if defined(SHROTA_USE_AVX2)
constexpr int kActBias = 0;
inline __m128i hsum4_epi32(__m256i a, __m256i b, __m256i c, __m256i d) {
    const __m256i v = _mm256_hadd_epi32(_mm256_hadd_epi32(a, b), _mm256_hadd_epi32(c, d));
    return _mm_add_epi32(_mm256_castsi256_si128(v), _mm256_extracti128_si256(v, 1));
}
#endif
#if defined(SHROTA_USE_AVX512)
struct DotOps {
    using V = __m512i;
    static constexpr int MR = 4;  // activation rows per kernel call, as many as the registers hold
    static V zero() { return _mm512_setzero_si512(); }
    static __m128i hsum4(V a, V b, V c, V d) {
        const V ab = _mm512_add_epi32(_mm512_unpacklo_epi32(a, b), _mm512_unpackhi_epi32(a, b));
        const V cd = _mm512_add_epi32(_mm512_unpacklo_epi32(c, d), _mm512_unpackhi_epi32(c, d));
        const V v = _mm512_add_epi32(_mm512_unpacklo_epi64(ab, cd), _mm512_unpackhi_epi64(ab, cd));
        const __m256i h = _mm256_add_epi32(_mm512_castsi512_si256(v), _mm512_extracti64x4_epi64(v, 1));
        return _mm_add_epi32(_mm256_castsi256_si128(h), _mm256_extracti128_si256(h, 1));
    }
    static constexpr int W = 32;
    static V load_a(const uint8_t* p) { return _mm512_cvtepu8_epi16(_mm256_loadu_si256(reinterpret_cast<const __m256i*>(p))); }
    static V load_b(const int8_t* p) { return _mm512_cvtepi8_epi16(_mm256_loadu_si256(reinterpret_cast<const __m256i*>(p))); }
    static V step(V acc, V a, V b) { return _mm512_add_epi32(acc, _mm512_madd_epi16(a, b)); }
};
#elif defined(SHROTA_USE_AVX2)
struct DotOps {
    using V = __m256i;
    static constexpr int MR = 2;
    static V zero() { return _mm256_setzero_si256(); }
    static __m128i hsum4(V a, V b, V c, V d) { return hsum4_epi32(a, b, c, d); }
    static constexpr int W = 16;
    static V load_a(const uint8_t* p) { return _mm256_cvtepu8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p))); }
    static V load_b(const int8_t* p) { return _mm256_cvtepi8_epi16(_mm_loadu_si128(reinterpret_cast<const __m128i*>(p))); }
    static V step(V acc, V a, V b) { return _mm256_add_epi32(acc, _mm256_madd_epi16(a, b)); }
};
#elif defined(SHROTA_USE_NEON)
constexpr int kActBias = 128;
struct DotOps {
    using V = int32x4_t;
    static constexpr int MR = 4;
    static constexpr int W = 16;
    static V zero() { return vdupq_n_s32(0); }
    static int8x16_t load_a(const uint8_t* p) { return vreinterpretq_s8_u8(vld1q_u8(p)); }
    static int8x16_t load_b(const int8_t* p) { return vld1q_s8(p); }
    static V step(V acc, int8x16_t a, int8x16_t b) {
        acc = vpadalq_s16(acc, vmull_s8(vget_low_s8(a), vget_low_s8(b)));
        return vpadalq_s16(acc, vmull_high_s8(a, b));
    }
    static int32x4_t hsum4(V a, V b, V c, V d) { return vpaddq_s32(vpaddq_s32(a, b), vpaddq_s32(c, d)); }
};
#else
constexpr int kActBias = 0;
struct DotOps {
    struct V4 { int32_t v[4]; };
    using V = int32_t;
    static constexpr int MR = 1;
    static constexpr int W = 1;
    static V zero() { return 0; }
    static V load_a(const uint8_t* p) { return *p; }
    static V load_b(const int8_t* p) { return *p; }
    static V step(V acc, V a, V b) { return acc + a * b; }
    static V4 hsum4(V a, V b, V c, V d) { return {{a, b, c, d}}; }
};
#endif

// Scales one row of four sums and stores it (or adds it to y). Multiply and add round separately, as the
// Cast/Mul/Add nodes of the ONNX graph do.
struct RowStore {
    const int32_t* zoff;   // zero point times the weight sums, per column
    const float* bias;     // four values
    float scale, accum_scale;
    bool accum;
#if defined(SHROTA_USE_AVX2)
    void operator()(__m128i sum, float* y) const {
        const __m128i d = _mm_sub_epi32(sum, _mm_loadu_si128(reinterpret_cast<const __m128i*>(zoff)));
        __m128 v = _mm_add_ps(_mm_mul_ps(_mm_cvtepi32_ps(d), _mm_set1_ps(scale)), _mm_loadu_ps(bias));
        if (accum) v = _mm_add_ps(_mm_loadu_ps(y), _mm_mul_ps(v, _mm_set1_ps(accum_scale)));
        _mm_storeu_ps(y, v);
    }
#elif defined(SHROTA_USE_NEON)
    void operator()(int32x4_t sum, float* y) const {
        float32x4_t v = vaddq_f32(vmulq_n_f32(vcvtq_f32_s32(vsubq_s32(sum, vld1q_s32(zoff))), scale), vld1q_f32(bias));
        if (accum) v = vaddq_f32(vld1q_f32(y), vmulq_n_f32(v, accum_scale));
        vst1q_f32(y, v);
    }
#else
    void operator()(const DotOps::V4& sum, float* y) const {
        for (int c = 0; c < 4; ++c) {
            const float v = static_cast<float>(sum.v[c] - zoff[c]) * scale + bias[c];
            y[c] = accum ? y[c] + v * accum_scale : v;
        }
    }
#endif
};

// R activation rows x 4 weight rows, all of length K.
template <int R>
SHROTA_NOINLINE void dot_u8_i8_Rx4(const uint8_t* a, const int8_t* b, int K, const RowStore& store, float* y, size_t ldy) {
    using O = DotOps;
    typename O::V c[R][4];
    unroll<R>([&](auto r) SHROTA_LAMBDA { unroll<4>([&](auto j) SHROTA_LAMBDA { c[r][j] = O::zero(); }); });
    auto block = [&](const uint8_t* pa, size_t lda, const int8_t* pb, size_t ldb) SHROTA_LAMBDA {
        const auto b0 = O::load_b(pb), b1 = O::load_b(pb + ldb), b2 = O::load_b(pb + 2 * ldb), b3 = O::load_b(pb + 3 * ldb);
        unroll<R>([&](auto r) SHROTA_LAMBDA {
            const auto va = O::load_a(pa + r * lda);
            c[r][0] = O::step(c[r][0], va, b0);
            c[r][1] = O::step(c[r][1], va, b1);
            c[r][2] = O::step(c[r][2], va, b2);
            c[r][3] = O::step(c[r][3], va, b3);
        });
    };
    const size_t ld = static_cast<size_t>(K);
    int k = 0;
    for (; k + O::W <= K; k += O::W) block(a + k, ld, b + k, ld);
    if (k < K) {
        // Zero weights make the padding contribute nothing.
        uint8_t ta[R * O::W] = {};
        int8_t tb[4 * O::W] = {};
        const size_t rest = static_cast<size_t>(K - k);
        for (int r = 0; r < R; ++r) std::memcpy(ta + r * O::W, a + r * ld + k, rest);
        for (int j = 0; j < 4; ++j) std::memcpy(tb + j * O::W, b + j * ld + k, rest);
        block(ta, O::W, tb, O::W);
    }
    unroll<R>([&](auto r) SHROTA_LAMBDA { store(O::hsum4(c[r][0], c[r][1], c[r][2], c[r][3]), y + r * ldy); });
}

#if defined(SHROTA_PACKED_WEIGHTS)
// CPUs with a four-byte dot-product instruction read interleaved weights (see LinearI8::pack): every instruction
// feeds one sum per column, so there is nothing to add up across lanes.
struct PackedOps {
    static constexpr int L = kPackLanes;
#if defined(__AVX512VNNI__) && defined(SHROTA_USE_AVX512)
    using V = __m512i;
    static constexpr int R = 6, C = 4;
    static V zero() { return _mm512_setzero_si512(); }
    static V dup(const uint8_t* p) { int32_t v; std::memcpy(&v, p, 4); return _mm512_set1_epi32(v); }
    static V load(const int8_t* p) { return _mm512_loadu_si512(p); }
    // As asm because GCC's intrinsic casts between vector types, which doubles the registers the sums take and
    // spills them to the stack in the inner loop.
    static __attribute__((always_inline)) V dot(V acc, V a, V b) { __asm__("vpdpbusd %2, %1, %0" : "+v"(acc) : "v"(a), "v"(b)); return acc; }
    static void store(V sum, int32_t zp, const int32_t* row_sum, const float* bias, float scale, bool accum, float as, float* y) {
        const V d = _mm512_sub_epi32(sum, _mm512_mullo_epi32(_mm512_set1_epi32(zp), _mm512_loadu_si512(row_sum)));
        __m512 v = _mm512_mul_ps(_mm512_cvtepi32_ps(d), _mm512_set1_ps(scale));
        v = _mm512_add_ps(v, bias ? _mm512_loadu_ps(bias) : _mm512_setzero_ps());
        if (accum) v = _mm512_add_ps(_mm512_loadu_ps(y), _mm512_mul_ps(v, _mm512_set1_ps(as)));
        _mm512_storeu_ps(y, v);
    }
#elif defined(__AVXVNNI__)
    using V = __m256i;
    static constexpr int R = 6, C = 2;
    static V zero() { return _mm256_setzero_si256(); }
    static V dup(const uint8_t* p) { int32_t v; std::memcpy(&v, p, 4); return _mm256_set1_epi32(v); }
    static V load(const int8_t* p) { return _mm256_loadu_si256(reinterpret_cast<const __m256i*>(p)); }
    static __attribute__((always_inline)) V dot(V acc, V a, V b) { __asm__("%{vex%} vpdpbusd %2, %1, %0" : "+x"(acc) : "x"(a), "x"(b)); return acc; }
    static void store(V sum, int32_t zp, const int32_t* row_sum, const float* bias, float scale, bool accum, float as, float* y) {
        const V rs = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(row_sum));
        const V d = _mm256_sub_epi32(sum, _mm256_mullo_epi32(_mm256_set1_epi32(zp), rs));
        __m256 v = _mm256_mul_ps(_mm256_cvtepi32_ps(d), _mm256_set1_ps(scale));
        v = _mm256_add_ps(v, bias ? _mm256_loadu_ps(bias) : _mm256_setzero_ps());
        if (accum) v = _mm256_add_ps(_mm256_loadu_ps(y), _mm256_mul_ps(v, _mm256_set1_ps(as)));
        _mm256_storeu_ps(y, v);
    }
#else
    using V = int32x4_t;
    static constexpr int R = 6, C = 4;
    static V zero() { return vdupq_n_s32(0); }
    static int8x16_t dup(const uint8_t* p) { int32_t v; std::memcpy(&v, p, 4); return vreinterpretq_s8_s32(vdupq_n_s32(v)); }
    static int8x16_t load(const int8_t* p) { return vld1q_s8(p); }
    static V dot(V acc, int8x16_t a, int8x16_t b) { return vdotq_s32(acc, a, b); }
    static void store(V sum, int32_t zp, const int32_t* row_sum, const float* bias, float scale, bool accum, float as, float* y) {
        float32x4_t v = vmulq_n_f32(vcvtq_f32_s32(vsubq_s32(sum, vmulq_n_s32(vld1q_s32(row_sum), zp))), scale);
        v = vaddq_f32(v, bias ? vld1q_f32(bias) : vdupq_n_f32(0.0f));
        if (accum) v = vaddq_f32(vld1q_f32(y), vmulq_n_f32(v, as));
        vst1q_f32(y, v);
    }
#endif
};

// R activation rows x C strips of kPackLanes columns. Kept out of line: inlined, the caller's loop constants would
// compete with the sums for registers.
template <int R, int C>
SHROTA_NOINLINE void dot_packed(const uint8_t* a, const LinearI8& lin, int n0, int32_t zp, float scale, bool accum, float as, float* y) {
    using O = PackedOps;
    const size_t K = static_cast<size_t>(lin.K), strip = K * O::L;
    const int8_t* w = lin.w + static_cast<size_t>(n0) * K;
    typename O::V acc[R][C];
    unroll<R>([&](auto r) SHROTA_LAMBDA { unroll<C>([&](auto c) SHROTA_LAMBDA { acc[r][c] = O::zero(); }); });
    for (size_t k = 0; k < K; k += 4, w += 4 * O::L) {
        decltype(O::load(w)) b[C];
        unroll<C>([&](auto c) SHROTA_LAMBDA { b[c] = O::load(w + c * strip); });
        unroll<R>([&](auto r) SHROTA_LAMBDA {
            const auto va = O::dup(a + r * K + k);
            unroll<C>([&](auto c) SHROTA_LAMBDA { acc[r][c] = O::dot(acc[r][c], va, b[c]); });
        });
    }
    unroll<R>([&](auto r) SHROTA_LAMBDA {
        unroll<C>([&](auto c) SHROTA_LAMBDA {
            const int n = n0 + c * O::L;
            O::store(acc[r][c], zp, lin.row_sum.data() + n, lin.b ? lin.b + n : nullptr, scale, accum, as,
                     y + static_cast<size_t>(r) * lin.N + n);
        });
    });
}
template <int C>
inline void packed_columns(const uint8_t* q, int M, const LinearI8& lin, int n0, int32_t zp, float scale, bool accum, float as, float* y) {
    const size_t K = static_cast<size_t>(lin.K), N = static_cast<size_t>(lin.N);
    int m = 0;
    for (; m + PackedOps::R <= M; m += PackedOps::R)
        dot_packed<PackedOps::R, C>(q + m * K, lin, n0, zp, scale, accum, as, y + m * N);
    for (; m + 2 <= M; m += 2) dot_packed<2, C>(q + m * K, lin, n0, zp, scale, accum, as, y + m * N);
    for (; m < M; ++m) dot_packed<1, C>(q + m * K, lin, n0, zp, scale, accum, as, y + m * N);
}
#endif  // SHROTA_PACKED_WEIGHTS
#endif  // !SHROTA_USE_WASM

#if defined(SHROTA_USE_WASM)
inline int32_t hsum_i32x4(v128_t v) {
    return wasm_i32x4_extract_lane(v,0) + wasm_i32x4_extract_lane(v,1) +
           wasm_i32x4_extract_lane(v,2) + wasm_i32x4_extract_lane(v,3);
}
#ifndef SHROTA_WASM_ROW_TILE
#define SHROTA_WASM_ROW_TILE 48
#endif
#ifndef SHROTA_WASM_MR
#define SHROTA_WASM_MR 2
#endif
// Interleave R rows as int16: [r0 x8][r1 x8]..., zero-padded to Kp (a multiple of 16).
template <int R>
inline void pack_u8_i16(const uint8_t* src, int K, int Kp, int16_t* dst) {
    for (int r = 0; r < R; ++r) {
        const uint8_t* s = src + static_cast<size_t>(r) * K;
        int16_t* d = dst + r * 8;
        int k = 0;
        for (; k + 8 <= K; k += 8, d += R * 8) wasm_v128_store(d, wasm_u16x8_load8x8(s + k));
        for (; k < Kp; k += 8, d += R * 8)
            for (int i = 0; i < 8; ++i) d[i] = k + i < K ? s[k + i] : 0;
    }
}
inline void pack_i8_i16_x4(const int8_t* src, int K, int Kp, int16_t* dst) {
    const int8_t* s0 = src; const int8_t* s1 = s0 + K; const int8_t* s2 = s1 + K; const int8_t* s3 = s2 + K;
    int k = 0;
    for (; k + 8 <= K; k += 8, dst += 32) {
        wasm_v128_store(dst, wasm_i16x8_load8x8(s0 + k));
        wasm_v128_store(dst + 8, wasm_i16x8_load8x8(s1 + k));
        wasm_v128_store(dst + 16, wasm_i16x8_load8x8(s2 + k));
        wasm_v128_store(dst + 24, wasm_i16x8_load8x8(s3 + k));
    }
    for (; k < Kp; k += 8, dst += 32)
        for (int c = 0; c < 4; ++c)
            for (int i = 0; i < 8; ++i) dst[c * 8 + i] = k + i < K ? src[static_cast<size_t>(c) * K + k + i] : 0;
}
// [hsum(a), hsum(b), hsum(c), hsum(d)]
inline v128_t hsum4_i32x4(v128_t a, v128_t b, v128_t c, v128_t d) {
    v128_t ab = wasm_i32x4_add(wasm_i32x4_shuffle(a, b, 0, 4, 1, 5), wasm_i32x4_shuffle(a, b, 2, 6, 3, 7));
    v128_t cd = wasm_i32x4_add(wasm_i32x4_shuffle(c, d, 0, 4, 1, 5), wasm_i32x4_shuffle(c, d, 2, 6, 3, 7));
    return wasm_i32x4_add(wasm_i64x2_shuffle(ab, cd, 0, 2), wasm_i64x2_shuffle(ab, cd, 1, 3));
}
// R packed rows of A x 4 packed rows of B -> R rows of 4 int32 sums. Exact: no saturation.
template <int R>
inline void dot_i16_Rx4_wasm(const int16_t* a, const int16_t* b, int Kp, v128_t* out) {
    v128_t c[R][4];
    for (int r = 0; r < R; ++r) for (int j = 0; j < 4; ++j) c[r][j] = wasm_i32x4_splat(0);
    for (int k = 0; k < Kp; k += 16, a += R * 16, b += 64) {
        for (int u = 0; u < 2; ++u) {
            v128_t va[R];
            for (int r = 0; r < R; ++r) va[r] = wasm_v128_load(a + (u * R + r) * 8);
            for (int j = 0; j < 4; ++j) {
                const v128_t vb = wasm_v128_load(b + (u * 4 + j) * 8);
                for (int r = 0; r < R; ++r) c[r][j] = wasm_i32x4_add(c[r][j], wasm_i32x4_dot_i16x8(va[r], vb));
            }
        }
    }
    for (int r = 0; r < R; ++r) out[r] = hsum4_i32x4(c[r][0], c[r][1], c[r][2], c[r][3]);
}
inline int32_t dot_u8_i8_wasm(const uint8_t* a, const int8_t* b, int K) {
    v128_t c0 = wasm_i32x4_splat(0), c1 = wasm_i32x4_splat(0);
    int k = 0;
    for (; k + 16 <= K; k += 16) {
        v128_t va = wasm_v128_load(a + k), vb = wasm_v128_load(b + k);
        c0 = wasm_i32x4_add(c0, wasm_i32x4_dot_i16x8(wasm_u16x8_extend_low_u8x16(va), wasm_i16x8_extend_low_i8x16(vb)));
        c1 = wasm_i32x4_add(c1, wasm_i32x4_dot_i16x8(wasm_u16x8_extend_high_u8x16(va), wasm_i16x8_extend_high_i8x16(vb)));
    }
    int32_t s = hsum_i32x4(wasm_i32x4_add(c0, c1));
    for (; k < K; ++k) s += static_cast<int32_t>(a[k]) * static_cast<int32_t>(b[k]);
    return s;
}
#endif

struct QuantBuf {
    std::vector<uint8_t> q;
#if defined(SHROTA_USE_WASM)
    std::vector<int16_t> a16, b16;
#endif
    void ensure(size_t n) { if (q.size() < n) q.resize(n); }
};

inline void linear_i8_gemm(
    const float* x, int M, const LinearI8& lin, float* y,
    QuantBuf& qb, ThreadPool& pool, bool accum = false, float accum_scale = 1.0f)
{
    const int N = lin.N, K = lin.K;
    qb.ensure(static_cast<size_t>(M) * K);
    float scale_a = 0.0f;
    int32_t zp_a = 0;
    dynamic_quantize_u8(x, M * K, qb.q.data(), scale_a, zp_a);
    const float total_scale = scale_a * lin.scale;

#if defined(SHROTA_USE_WASM)
    // Widen each activation row and each weight block to int16 once, then reuse them across
    // the whole tile. Same exact int32 sums as the scalar path.
    const int N4 = N & ~3; // columns N4..N-1 take the generic path below
    {
        constexpr int MR = SHROTA_WASM_MR;
        const int Kp = (K + 15) & ~15;
        const int tile = std::min(M, SHROTA_WASM_ROW_TILE / MR * MR);
        if (qb.a16.size() < static_cast<size_t>(tile) * Kp) qb.a16.resize(static_cast<size_t>(tile) * Kp);
        if (qb.b16.size() < static_cast<size_t>(4) * Kp) qb.b16.resize(static_cast<size_t>(4) * Kp);
        int16_t* a16 = qb.a16.data();
        int16_t* b16 = qb.b16.data();
        const v128_t vscale = wasm_f32x4_splat(total_scale);
        const v128_t vacc = wasm_f32x4_splat(accum_scale);
        const v128_t vzero = wasm_f32x4_splat(0.0f);
        for (int m0 = 0; m0 < M; m0 += tile) {
            const int Mt = std::min(tile, M - m0);
            const int Mr = Mt / MR * MR;
            const uint8_t* q0 = qb.q.data() + static_cast<size_t>(m0) * K;
            for (int m = 0; m < Mr; m += MR)
                pack_u8_i16<MR>(q0 + static_cast<size_t>(m) * K, K, Kp, a16 + static_cast<size_t>(m) * Kp);
            for (int m = Mr; m < Mt; ++m)
                pack_u8_i16<1>(q0 + static_cast<size_t>(m) * K, K, Kp, a16 + static_cast<size_t>(m) * Kp);
            for (int n0 = 0; n0 < N4; n0 += 4) {
                int32_t zoff[4];
                for (int c = 0; c < 4; ++c) zoff[c] = zp_a * lin.row_sum[n0 + c];
                pack_i8_i16_x4(lin.w + static_cast<size_t>(n0) * K, K, Kp, b16);
                const v128_t vzoff = wasm_v128_load(zoff);
                const v128_t vbias = lin.b ? wasm_v128_load(lin.b + n0) : vzero;
                auto store = [&](int m, v128_t acc) {
                    float* yr = y + static_cast<size_t>(m0 + m) * N + n0;
                    v128_t v = wasm_f32x4_add(wasm_f32x4_mul(wasm_f32x4_convert_i32x4(wasm_i32x4_sub(acc, vzoff)), vscale), vbias);
                    if (accum) v = wasm_f32x4_add(wasm_v128_load(yr), wasm_f32x4_mul(v, vacc));
                    wasm_v128_store(yr, v);
                };
                v128_t acc[MR];
                for (int m = 0; m < Mr; m += MR) {
                    dot_i16_Rx4_wasm<MR>(a16 + static_cast<size_t>(m) * Kp, b16, Kp, acc);
                    for (int r = 0; r < MR; ++r) store(m + r, acc[r]);
                }
                for (int m = Mr; m < Mt; ++m) {
                    dot_i16_Rx4_wasm<1>(a16 + static_cast<size_t>(m) * Kp, b16, Kp, acc);
                    store(m, acc[0]);
                }
            }
        }
    }
    for (int m = 0; m < M && N4 < N; ++m) {
        const uint8_t* ar = qb.q.data() + static_cast<size_t>(m) * K;
        float* yr = y + static_cast<size_t>(m) * N;
        for (int n = N4; n < N; ++n) {
            const int32_t d = dot_u8_i8_wasm(ar, lin.w + static_cast<size_t>(n) * K, K) - zp_a * lin.row_sum[n];
            const float v = static_cast<float>(d) * total_scale + (lin.b ? lin.b[n] : 0.0f);
            if (accum) yr[n] += v * accum_scale; else yr[n] = v;
        }
    }
#else
    if (kActBias != 0)
        for (size_t i = 0, n = static_cast<size_t>(M) * K; i < n; ++i) qb.q[i] ^= 0x80;
    const int64_t int8_ops = static_cast<int64_t>(M) * N * K / 8; // int8 runs at several times the float rate
#if defined(SHROTA_PACKED_WEIGHTS)
    if (lin.packed) {
        constexpr int C = PackedOps::C, L = PackedOps::L;
        pool.parallel_for((N + C * L - 1) / (C * L), int8_ops, [&](int g) {
            const int n0 = g * C * L;
            if (n0 + C * L <= N) {
                packed_columns<C>(qb.q.data(), M, lin, n0, zp_a - kActBias, total_scale, accum, accum_scale, y);
            } else {
                for (int n = n0; n < N; n += L)
                    packed_columns<1>(qb.q.data(), M, lin, n, zp_a - kActBias, total_scale, accum, accum_scale, y);
            }
        });
        return;
    }
#endif
    // Threads split the output columns. Within a share, a tile of activation rows stays in cache while the
    // weights stream past it.
    const int n_blocks = (N + 3) / 4;
    const int shares = std::min(n_blocks, pool.num_threads() > 1 ? pool.num_threads() * 4 : 1);
    constexpr int MR = DotOps::MR;
    const int tile = std::max(MR, 24576 / std::max(1, K) / MR * MR);
    pool.parallel_for(shares, int8_ops, [&](int share) {
        const int nb0 = static_cast<int>(static_cast<int64_t>(n_blocks) * share / shares);
        const int nb1 = static_cast<int>(static_cast<int64_t>(n_blocks) * (share + 1) / shares);
        std::vector<int8_t> tail_w;
        for (int m0 = 0; m0 < M; m0 += tile) {
            const int m1 = std::min(M, m0 + tile);
            for (int nb = nb0; nb < nb1; ++nb) {
                const int n0 = nb * 4, n_valid = std::min(4, N - n0);
                int32_t zoff[4] = {};
                float bias[4] = {};
                for (int c = 0; c < n_valid; ++c) {
                    zoff[c] = (zp_a - kActBias) * lin.row_sum[n0 + c];
                    if (lin.b) bias[c] = lin.b[n0 + c];
                }
                const RowStore store{zoff, bias, total_scale, accum_scale, accum};
                const int8_t* w = lin.w + static_cast<size_t>(n0) * K;
                if (n_valid == 4) {
                    int m = m0;
                    for (; m + MR <= m1; m += MR)
                        dot_u8_i8_Rx4<MR>(qb.q.data() + static_cast<size_t>(m) * K, w, K, store, y + static_cast<size_t>(m) * N + n0, N);
                    for (; m < m1; ++m)
                        dot_u8_i8_Rx4<1>(qb.q.data() + static_cast<size_t>(m) * K, w, K, store, y + static_cast<size_t>(m) * N + n0, N);
                    continue;
                }
                // Last 1-3 columns: pad the weights to four rows and keep only the valid outputs.
                tail_w.assign(static_cast<size_t>(4) * K, 0);
                std::memcpy(tail_w.data(), w, static_cast<size_t>(n_valid) * K);
                for (int m = m0; m < m1; ++m) {
                    float* yr = y + static_cast<size_t>(m) * N + n0;
                    float t[4] = {};
                    std::memcpy(t, yr, static_cast<size_t>(n_valid) * sizeof(float));
                    dot_u8_i8_Rx4<1>(qb.q.data() + static_cast<size_t>(m) * K, tail_w.data(), K, store, t, 4);
                    std::memcpy(yr, t, static_cast<size_t>(n_valid) * sizeof(float));
                }
            }
        }
    });
#endif
}

// ============================================================================
// Shrota Conformer-CTC Model (Unified Offline + Stateful Streaming)
// ============================================================================
struct ConformerBlock {
    LayerNormF32 ff1_n, att_n, conv_n, conv_n2, ff2_n, out_n;
    LinearI8 ff1_a, ff1_b, att_qkv, att_o, conv_pw1, conv_pw2, ff2_a, ff2_b;
    const float* conv_dw_w = nullptr;
    const float* conv_dw_b = nullptr;
};

class ConformerModel {
public:
    int n_mels = 0, d_model = 0, n_layers = 0, n_heads = 0, dh = 0, d_ff = 0;
    int conv_kernel = 0, vocab_size = 0;
    int chunk_frames = 8, left_chunks = 32, max_cache_len = 256;
    int has_enc_hidden = 1;
    float ln_eps = 1e-5f;
    std::vector<int> inter_layers;
    std::vector<float> inv_freq;

    std::vector<float> sub_c1_repack, sub_c2_repack;
    const float* sub_c1_b = nullptr;
    const float* sub_c2_b = nullptr;
    LinearI8 sub_proj;
    LayerNormF32 sub_norm;

    std::vector<ConformerBlock> blocks;
    LinearF32 head, sc_proj;
    LinearI8 head_q, sc_proj_q;
    bool has_head_q = false;

    int64_t stream_offset = 0;
    std::vector<float> cache_k, cache_v, cache_conv, cache_sub1, cache_sub2;

    void set_threads(int n) { pool_.set_threads(n); }

    bool load(GGUFFile&& gguf, std::string& err) {
        gguf_ = std::move(gguf);
        if (gguf_.get_str("general.architecture") != "shrota-conformer") {
            err = "expected general.architecture=shrota-conformer"; return false;
        }
        n_mels = static_cast<int>(gguf_.get_u32("shrota.n_mels", 80));
        d_model = static_cast<int>(gguf_.get_u32("shrota.d_model", 288));
        n_layers = static_cast<int>(gguf_.get_u32("shrota.n_layers", 14));
        n_heads = static_cast<int>(gguf_.get_u32("shrota.n_heads", 4));
        d_ff = static_cast<int>(gguf_.get_u32("shrota.d_ff", 1152));
        conv_kernel = static_cast<int>(gguf_.get_u32("shrota.conv_kernel", 31));
        vocab_size = static_cast<int>(gguf_.get_u32("shrota.vocab_size", 512));
        chunk_frames = static_cast<int>(gguf_.get_u32("shrota.chunk_frames", 8));
        left_chunks = static_cast<int>(gguf_.get_u32("shrota.left_chunks", 32));
        max_cache_len = static_cast<int>(gguf_.get_u32("shrota.max_cache_len", 256));
        has_enc_hidden = static_cast<int>(gguf_.get_u32("shrota.has_enc_hidden", 1));
        ln_eps = gguf_.get_f32("shrota.ln_eps", 1e-5f);
        if (n_heads <= 0 || d_model <= 0 || d_model % n_heads != 0 || ((d_model / n_heads) % 2) != 0) {
            err = "invalid d_model/n_heads"; return false;
        }
        if (conv_kernel < 1 || conv_kernel > kMaxConvKernel) {
            err = "invalid conv_kernel"; return false;
        }
        // Tensor shapes below pin d_model, d_ff, n_mels and vocab_size; these three only size buffers.
        if (n_layers < 1 || n_layers > 1024 || chunk_frames < 1 || chunk_frames > 4096 || left_chunks < 0 || left_chunks > 4096 ||
            max_cache_len < 1 || max_cache_len > 65536) {
            err = "invalid layer or cache size"; return false;
        }
        dh = d_model / n_heads;

        inter_layers.clear();
        std::string il = gguf_.get_str("shrota.inter_layers");
        if (!il.empty()) {
            std::stringstream ss(il);
            std::string tok;
            while (std::getline(ss, tok, ',')) {
                if (tok.empty()) continue;
                char* end = nullptr;
                const long v = std::strtol(tok.c_str(), &end, 10);
                if (*end != '\0' || v < 0 || v >= n_layers) { err = "invalid inter_layers"; return false; }
                inter_layers.push_back(static_cast<int>(v));
            }
        }
        inv_freq.resize(dh / 2);
        for (int i = 0; i < dh / 2; ++i)
            inv_freq[i] = 1.0f / std::pow(10000.0f, static_cast<float>(2 * i) / static_cast<float>(dh));

        auto req_f32 = [&](const std::string& name, int64_t expected_nel) -> const float* {
            const auto* t = gguf_.find(name);
            if (!t || t->type != GGML_TYPE_F32 || t->numel() != expected_nel) {
                err = "missing/bad F32 tensor: " + name; return nullptr;
            }
            return reinterpret_cast<const float*>(t->ptr);
        };
        const float* c1w = req_f32("sub.c1.weight", static_cast<int64_t>(d_model) * n_mels * 3);
        sub_c1_b = req_f32("sub.c1.bias", d_model);
        const float* c2w = req_f32("sub.c2.weight", static_cast<int64_t>(d_model) * d_model * 3);
        sub_c2_b = req_f32("sub.c2.bias", d_model);
        if (!c1w || !sub_c1_b || !c2w || !sub_c2_b) return false;

        sub_c1_repack.resize(static_cast<size_t>(d_model) * 3 * n_mels);
        for (int co = 0; co < d_model; ++co)
            for (int tap = 0; tap < 3; ++tap)
                for (int ci = 0; ci < n_mels; ++ci)
                    sub_c1_repack[(static_cast<size_t>(co) * 3 + tap) * n_mels + ci] =
                        c1w[(static_cast<size_t>(co) * n_mels + ci) * 3 + tap];
        sub_c2_repack.resize(static_cast<size_t>(d_model) * 3 * d_model);
        for (int co = 0; co < d_model; ++co)
            for (int tap = 0; tap < 3; ++tap)
                for (int ci = 0; ci < d_model; ++ci)
                    sub_c2_repack[(static_cast<size_t>(co) * 3 + tap) * d_model + ci] =
                        c2w[(static_cast<size_t>(co) * d_model + ci) * 3 + tap];

        if (!sub_proj.load(gguf_, "sub.proj", d_model, d_model, true, err)) return false;
        if (!sub_norm.load(gguf_, "sub.norm", d_model, err)) return false;

        blocks.resize(n_layers);
        for (int i = 0; i < n_layers; ++i) {
            std::string gp = "blk." + std::to_string(i);
            auto& b = blocks[i];
            if (!b.ff1_n.load(gguf_, gp + ".ff1.n", d_model, err)) return false;
            if (!b.ff1_a.load(gguf_, gp + ".ff1.a", d_ff, d_model, true, err)) return false;
            if (!b.ff1_b.load(gguf_, gp + ".ff1.b", d_model, d_ff, true, err)) return false;
            if (!b.att_n.load(gguf_, gp + ".att.n", d_model, err)) return false;
            if (!b.att_qkv.load(gguf_, gp + ".att.qkv", 3 * d_model, d_model, true, err)) return false;
            if (!b.att_o.load(gguf_, gp + ".att.o", d_model, d_model, true, err)) return false;
            if (!b.conv_n.load(gguf_, gp + ".conv.n", d_model, err)) return false;
            if (!b.conv_pw1.load(gguf_, gp + ".conv.pw1", 2 * d_model, d_model, true, err)) return false;
            b.conv_dw_w = req_f32(gp + ".conv.dw.weight", static_cast<int64_t>(d_model) * conv_kernel);
            b.conv_dw_b = req_f32(gp + ".conv.dw.bias", d_model);
            if (!b.conv_dw_w || !b.conv_dw_b) return false;
            if (!b.conv_n2.load(gguf_, gp + ".conv.n2", d_model, err)) return false;
            if (!b.conv_pw2.load(gguf_, gp + ".conv.pw2", d_model, d_model, true, err)) return false;
            if (!b.ff2_n.load(gguf_, gp + ".ff2.n", d_model, err)) return false;
            if (!b.ff2_a.load(gguf_, gp + ".ff2.a", d_ff, d_model, true, err)) return false;
            if (!b.ff2_b.load(gguf_, gp + ".ff2.b", d_model, d_ff, true, err)) return false;
            if (!b.out_n.load(gguf_, gp + ".out", d_model, err)) return false;
        }
        if (!head.load(gguf_, "head", vocab_size, d_model, true, err)) return false;
        if (!sc_proj.load(gguf_, "sc_proj", d_model, vocab_size, false, err)) return false;

        std::string tmp_err;
        if (gguf_.find("head_q.weight") && gguf_.find("sc_proj_q.weight")) {
            if (head_q.load(gguf_, "head_q", vocab_size, d_model, false, tmp_err) && sc_proj_q.load(gguf_, "sc_proj_q", d_model, vocab_size, false, tmp_err)) {
                head_q.b = head.b;
                has_head_q = true;
            }
        }
        stream_reset();
        return true;
    }

    void stream_reset() {
        stream_offset = 0;
        size_t kv_sz = static_cast<size_t>(n_layers) * n_heads * max_cache_len * dh;
        cache_k.assign(kv_sz, 0.0f);
        cache_v.assign(kv_sz, 0.0f);
        cache_conv.assign(static_cast<size_t>(n_layers) * d_model * (conv_kernel - 1), 0.0f);
        cache_sub1.assign(static_cast<size_t>(n_mels), 0.0f);
        cache_sub2.assign(static_cast<size_t>(d_model), 0.0f);
    }

    int offline_out_len(int T_mel) const {
        if (T_mel < 1) return 0;
        int l1 = (T_mel - 1) / 2 + 1;
        return (l1 - 1) / 2 + 1;
    }

    int run_offline(const float* feats, int T_mel, float* out_logp, float* out_hidden = nullptr) {
        if (T_mel < 4) return 0;
        const int l1 = (T_mel - 1) / 2 + 1;
        const int T = (l1 - 1) / 2 + 1;
        ensure_scratch(T, l1);

        conv1d_k3_s2_p1_silu_gemm(feats, T_mel, n_mels, sub_c1_repack.data(), sub_c1_b, d_model, s_h1_.data(), l1);
        conv1d_k3_s2_p1_silu_gemm(s_h1_.data(), l1, d_model, sub_c2_repack.data(), sub_c2_b, d_model, s_h2_.data(), T);
        linear_i8_gemm(s_h2_.data(), T, sub_proj, s_tmp_.data(), qb_, pool_);
        layernorm(s_tmp_.data(), sub_norm, s_x_.data(), T, ln_eps, pool_);

        s_cos_.resize(static_cast<size_t>(T) * (dh / 2));
        s_sin_.resize(static_cast<size_t>(T) * (dh / 2));
        for (int t = 0; t < T; ++t)
            for (int i = 0; i < dh / 2; ++i) {
                float a = static_cast<float>(t) * inv_freq[i];
                s_cos_[static_cast<size_t>(t) * (dh / 2) + i] = std::cos(a);
                s_sin_[static_cast<size_t>(t) * (dh / 2) + i] = std::sin(a);
            }

        for (int li = 0; li < n_layers; ++li) {
            const auto& blk = blocks[li];
            run_ff_residual(blk.ff1_n, blk.ff1_a, blk.ff1_b, T);
            run_mhsa_offline(blk, T);
            run_conv_module(blk, T, nullptr);
            run_ff_residual(blk.ff2_n, blk.ff2_a, blk.ff2_b, T);
            layernorm(s_x_.data(), blk.out_n, s_x_.data(), T, ln_eps, pool_);
            if (is_inter_layer(li) && li + 1 < n_layers) {
                apply_self_cond(T, has_head_q && li == inter_layers[0]);
            }
        }

        if (out_hidden) std::memcpy(out_hidden, s_x_.data(), static_cast<size_t>(T) * d_model * sizeof(float));
        linear_f32_gemm(s_x_.data(), T, head, s_logits_.data(), pool_);
        for (int t = 0; t < T; ++t)
            log_softmax_row(s_logits_.data() + static_cast<size_t>(t) * vocab_size,
                            out_logp + static_cast<size_t>(t) * vocab_size, vocab_size);
        return T;
    }

    int stream_step(const float* feats, int T_mel, float* out_logp, float* out_hidden = nullptr) {
        if (T_mel <= 0 || (T_mel % 4) != 0) return -1;
        const int l1 = T_mel / 2;
        const int C = T_mel / 4;
        ensure_scratch(C, l1, max_cache_len + C);

        conv1d_k3_s2_stream_silu_gemm(feats, T_mel, n_mels, cache_sub1.data(), sub_c1_repack.data(), sub_c1_b, d_model, s_h1_.data(), l1);
        std::memcpy(cache_sub1.data(), feats + static_cast<size_t>(T_mel - 1) * n_mels, static_cast<size_t>(n_mels) * sizeof(float));

        conv1d_k3_s2_stream_silu_gemm(s_h1_.data(), l1, d_model, cache_sub2.data(), sub_c2_repack.data(), sub_c2_b, d_model, s_h2_.data(), C);
        std::memcpy(cache_sub2.data(), s_h1_.data() + static_cast<size_t>(l1 - 1) * d_model, static_cast<size_t>(d_model) * sizeof(float));

        linear_i8_gemm(s_h2_.data(), C, sub_proj, s_tmp_.data(), qb_, pool_);
        layernorm(s_tmp_.data(), sub_norm, s_x_.data(), C, ln_eps, pool_);

        s_cos_.resize(static_cast<size_t>(C) * (dh / 2));
        s_sin_.resize(static_cast<size_t>(C) * (dh / 2));
        for (int t = 0; t < C; ++t) {
            float pos = static_cast<float>(stream_offset + t);
            for (int i = 0; i < dh / 2; ++i) {
                float a = pos * inv_freq[i];
                s_cos_[static_cast<size_t>(t) * (dh / 2) + i] = std::cos(a);
                s_sin_[static_cast<size_t>(t) * (dh / 2) + i] = std::sin(a);
            }
        }

        const int valid_cache = static_cast<int>(std::min<int64_t>(stream_offset, max_cache_len));
        const int km1 = conv_kernel - 1;
        for (int li = 0; li < n_layers; ++li) {
            const auto& blk = blocks[li];
            run_ff_residual(blk.ff1_n, blk.ff1_a, blk.ff1_b, C);
            run_mhsa_stream(blk, li, C, valid_cache);
            run_conv_module(blk, C, cache_conv.data() + static_cast<size_t>(li) * d_model * km1);
            run_ff_residual(blk.ff2_n, blk.ff2_a, blk.ff2_b, C);
            layernorm(s_x_.data(), blk.out_n, s_x_.data(), C, ln_eps, pool_);
            if (is_inter_layer(li) && li + 1 < n_layers) {
                apply_self_cond(C, has_head_q && li == inter_layers[0]);
            }
        }

        stream_offset += C;
        if (out_hidden) std::memcpy(out_hidden, s_x_.data(), static_cast<size_t>(C) * d_model * sizeof(float));
        linear_f32_gemm(s_x_.data(), C, head, s_logits_.data(), pool_);
        for (int t = 0; t < C; ++t)
            log_softmax_row(s_logits_.data() + static_cast<size_t>(t) * vocab_size,
                            out_logp + static_cast<size_t>(t) * vocab_size, vocab_size);
        return C;
    }

private:
    GGUFFile gguf_;
    ThreadPool pool_{1};
    QuantBuf qb_;

    std::vector<float> s_im2col_, s_h1_, s_h2_, s_x_, s_tmp_, s_ff_, s_qkv_, s_attn_, s_glu_, s_glu_out_, s_dw_, s_logits_;
    std::vector<float> s_cos_, s_sin_, s_scores_, s_kfull_, s_vfull_;

    void ensure_scratch(int T, int l1, int max_kv = 0) {
        size_t im_need = std::max(static_cast<size_t>(l1) * 3 * n_mels, static_cast<size_t>(T) * 3 * d_model);
        if (s_im2col_.size() < im_need) s_im2col_.resize(im_need);
        s_h1_.resize(static_cast<size_t>(l1) * d_model);
        s_h2_.resize(static_cast<size_t>(T) * d_model);
        s_x_.resize(static_cast<size_t>(T) * d_model);
        s_tmp_.resize(static_cast<size_t>(T) * d_model);
        s_ff_.resize(static_cast<size_t>(T) * d_ff);
        s_qkv_.resize(static_cast<size_t>(T) * 3 * d_model);
        s_attn_.resize(static_cast<size_t>(T) * d_model);
        s_glu_.resize(static_cast<size_t>(T) * 2 * d_model);
        s_glu_out_.resize(static_cast<size_t>(T) * d_model);
        s_dw_.resize(static_cast<size_t>(d_model) * (conv_kernel - 1 + T));
        s_logits_.resize(static_cast<size_t>(T) * vocab_size);
        int kv_len = max_kv > 0 ? max_kv : T;
        s_scores_.resize(static_cast<size_t>(n_heads) * std::max(T, kQueryTile) * kv_len);
        s_kfull_.resize(n_heads * keys_size(kv_len, dh));
        s_vfull_.resize(static_cast<size_t>(n_heads) * kv_len * dh);
        qb_.ensure(static_cast<size_t>(T) * std::max({d_model, d_ff, vocab_size}));
    }

    bool is_inter_layer(int idx) const {
        for (int il : inter_layers) if (il == idx) return true;
        return false;
    }

    void conv1d_k3_s2_p1_silu_gemm(
        const float* x, int T_in, int C_in, const float* w_repack, const float* b, int C_out, float* y, int T_out)
    {
        const int K = 3 * C_in;
        for (int t = 0; t < T_out; ++t) {
            float* dst = s_im2col_.data() + static_cast<size_t>(t) * K;
            int base = t * 2 - 1;
            for (int tap = 0; tap < 3; ++tap) {
                int ti = base + tap;
                if (ti >= 0 && ti < T_in)
                    std::memcpy(dst + tap * C_in, x + static_cast<size_t>(ti) * C_in, static_cast<size_t>(C_in) * sizeof(float));
                else
                    std::memset(dst + tap * C_in, 0, static_cast<size_t>(C_in) * sizeof(float));
            }
        }
        sgemm_f32_nt(s_im2col_.data(), T_out, K, w_repack, C_out, b, y, pool_, false);
        silu_vec(y, static_cast<size_t>(T_out) * C_out);
    }

    void conv1d_k3_s2_stream_silu_gemm(
        const float* x, int T_in, int C_in, const float* cache1, const float* w_repack, const float* b, int C_out, float* y, int T_out)
    {
        (void)T_in;
        const int K = 3 * C_in;
        for (int t = 0; t < T_out; ++t) {
            float* dst = s_im2col_.data() + static_cast<size_t>(t) * K;
            int p = t * 2;
            const float* f0 = (p == 0) ? cache1 : (x + static_cast<size_t>(p - 1) * C_in);
            std::memcpy(dst, f0, static_cast<size_t>(C_in) * sizeof(float));
            std::memcpy(dst + C_in, x + static_cast<size_t>(p) * C_in, static_cast<size_t>(C_in) * sizeof(float));
            std::memcpy(dst + 2 * C_in, x + static_cast<size_t>(p + 1) * C_in, static_cast<size_t>(C_in) * sizeof(float));
        }
        sgemm_f32_nt(s_im2col_.data(), T_out, K, w_repack, C_out, b, y, pool_, false);
        silu_vec(y, static_cast<size_t>(T_out) * C_out);
    }

    void apply_rope_inplace(float* v, int t_idx) const {
        const int half = dh / 2;
        const float* cs = s_cos_.data() + static_cast<size_t>(t_idx) * half;
        const float* sn = s_sin_.data() + static_cast<size_t>(t_idx) * half;
        for (int i = 0; i < half; ++i) {
            float x1 = v[i], x2 = v[i + half];
            v[i]        = x1 * cs[i] - x2 * sn[i];
            v[i + half] = x1 * sn[i] + x2 * cs[i];
        }
    }

    void run_ff_residual(const LayerNormF32& ln, const LinearI8& a, const LinearI8& b, int T) {
        layernorm(s_x_.data(), ln, s_tmp_.data(), T, ln_eps, pool_);
        linear_i8_gemm(s_tmp_.data(), T, a, s_ff_.data(), qb_, pool_);
        if (pool_.num_threads() > 1) {
            pool_.parallel_for(T, static_cast<int64_t>(T) * d_ff * 8, [&](int t) { silu_vec(s_ff_.data() + static_cast<size_t>(t) * d_ff, d_ff); });
        } else {
            silu_vec(s_ff_.data(), static_cast<size_t>(T) * d_ff);
        }
        linear_i8_gemm(s_ff_.data(), T, b, s_x_.data(), qb_, pool_, true, 0.5f);
    }

    void run_mhsa_offline(const ConformerBlock& blk, int T) {
        layernorm(s_x_.data(), blk.att_n, s_tmp_.data(), T, ln_eps, pool_);
        linear_i8_gemm(s_tmp_.data(), T, blk.att_qkv, s_qkv_.data(), qb_, pool_);

        for (int t = 0; t < T; ++t) {
            float* row = s_qkv_.data() + static_cast<size_t>(t) * 3 * d_model;
            for (int h = 0; h < n_heads; ++h) {
                apply_rope_inplace(row + h * dh, t);
                apply_rope_inplace(row + d_model + h * dh, t);
            }
        }
        const float scale = 1.0f / std::sqrt(static_cast<float>(dh));
        const int stride = 3 * d_model;
        pool_.parallel_for(n_heads, static_cast<int64_t>(T) * T * d_model * 2, [&](int h) {
            // Contiguous per-head K/V: the interleaved qkv rows are 3 * d_model floats apart.
            float* kf = s_kfull_.data() + static_cast<size_t>(h) * keys_size(T, dh);
            float* vf = s_vfull_.data() + static_cast<size_t>(h) * T * dh;
            const float* q = s_qkv_.data() + h * dh;
            pack_keys(q + d_model, static_cast<size_t>(stride), T, dh, kf);
            for (int t = 0; t < T; ++t)
                std::memcpy(vf + static_cast<size_t>(t) * dh, q + 2 * d_model + static_cast<size_t>(t) * stride, static_cast<size_t>(dh) * sizeof(float));
            attend(q, static_cast<size_t>(stride), T, kf, vf, T, dh, scale,
                   s_scores_.data() + static_cast<size_t>(h) * kQueryTile * T, s_attn_.data() + h * dh, static_cast<size_t>(d_model));
        });
        linear_i8_gemm(s_attn_.data(), T, blk.att_o, s_x_.data(), qb_, pool_, true, 1.0f);
    }

    void run_mhsa_stream(const ConformerBlock& blk, int li, int C, int valid_cache) {
        layernorm(s_x_.data(), blk.att_n, s_tmp_.data(), C, ln_eps, pool_);
        linear_i8_gemm(s_tmp_.data(), C, blk.att_qkv, s_qkv_.data(), qb_, pool_);

        const int L = max_cache_len, total_k = L + C, k_start = L - valid_cache;
        const int stride = 3 * d_model;
        const float scale = 1.0f / std::sqrt(static_cast<float>(dh));

        for (int t = 0; t < C; ++t) {
            float* row = s_qkv_.data() + static_cast<size_t>(t) * stride;
            for (int h = 0; h < n_heads; ++h) {
                apply_rope_inplace(row + h * dh, t);
                apply_rope_inplace(row + d_model + h * dh, t);
            }
        }
        for (int h = 0; h < n_heads; ++h) {
            float* ck = cache_k.data() + (static_cast<size_t>(li) * n_heads + h) * L * dh;
            float* cv = cache_v.data() + (static_cast<size_t>(li) * n_heads + h) * L * dh;
            float* kf = s_kfull_.data() + static_cast<size_t>(h) * total_k * dh;
            float* vf = s_vfull_.data() + static_cast<size_t>(h) * total_k * dh;
            std::memcpy(kf, ck, static_cast<size_t>(L) * dh * sizeof(float));
            std::memcpy(vf, cv, static_cast<size_t>(L) * dh * sizeof(float));
            for (int t = 0; t < C; ++t) {
                const float* row = s_qkv_.data() + static_cast<size_t>(t) * stride;
                std::memcpy(kf + static_cast<size_t>(L + t) * dh, row + d_model + h * dh, static_cast<size_t>(dh) * sizeof(float));
                std::memcpy(vf + static_cast<size_t>(L + t) * dh, row + 2 * d_model + h * dh, static_cast<size_t>(dh) * sizeof(float));
            }
            const int n_valid = total_k - k_start;
            for (int qi = 0; qi < C; ++qi) {
                const float* q = s_qkv_.data() + static_cast<size_t>(qi) * stride + h * dh;
                float* srow = s_scores_.data() + qi * total_k;
                dot_rows_f32(q, kf + static_cast<size_t>(k_start) * dh, n_valid, dh, srow);
                for (int ki = 0; ki < n_valid; ++ki) srow[ki] *= scale;
                softmax_row(srow, n_valid);
                weighted_rows_f32(srow, vf + static_cast<size_t>(k_start) * dh, n_valid, dh,
                                  s_attn_.data() + static_cast<size_t>(qi) * d_model + h * dh);
            }
            std::memcpy(ck, kf + static_cast<size_t>(C) * dh, static_cast<size_t>(L) * dh * sizeof(float));
            std::memcpy(cv, vf + static_cast<size_t>(C) * dh, static_cast<size_t>(L) * dh * sizeof(float));
        }
        linear_i8_gemm(s_attn_.data(), C, blk.att_o, s_x_.data(), qb_, pool_, true, 1.0f);
    }

    void run_conv_module(const ConformerBlock& blk, int T, float* conv_cache) {
        layernorm(s_x_.data(), blk.conv_n, s_tmp_.data(), T, ln_eps, pool_);
        linear_i8_gemm(s_tmp_.data(), T, blk.conv_pw1, s_glu_.data(), qb_, pool_);

        // Vectorized GLU: s_glu_out_[t, d] = u[t, d] * sigmoid(g[t, d])
        for (int t = 0; t < T; ++t) {
            const float* row = s_glu_.data() + static_cast<size_t>(t) * 2 * d_model;
            sigmoid_mul_vec(row, row + d_model, s_glu_out_.data() + static_cast<size_t>(t) * d_model, d_model);
        }
        const int km1 = conv_kernel - 1;
        const int Tcat = km1 + T;
        for (int d = 0; d < d_model; ++d) {
            float* dst = s_dw_.data() + static_cast<size_t>(d) * Tcat;
            if (conv_cache) std::memcpy(dst, conv_cache + static_cast<size_t>(d) * km1, static_cast<size_t>(km1) * sizeof(float));
            else std::memset(dst, 0, static_cast<size_t>(km1) * sizeof(float));
            for (int t = 0; t < T; ++t) dst[km1 + t] = s_glu_out_[static_cast<size_t>(t) * d_model + d];
        }
        pool_.parallel_for(d_model, static_cast<int64_t>(T) * d_model * conv_kernel, [&](int d) {
            const float* src = s_dw_.data() + static_cast<size_t>(d) * Tcat;
            const float* wd = blk.conv_dw_w + static_cast<size_t>(d) * conv_kernel;
            const float bd = blk.conv_dw_b[d];
            int t = 0;
            for (; t + FW <= T; t += FW) {
                float v[FW];
                fv_store(v, fv_add(dot_f32_lanes(wd, src + t, 1, conv_kernel), fv_set1(bd)));
                for (int j = 0; j < FW; ++j) s_tmp_[static_cast<size_t>(t + j) * d_model + d] = v[j];
            }
            if (t < T) {
                // Last frames: the same kernel on a zero-padded copy.
                float pad[kMaxConvKernel - 1 + FW] = {}, v[FW];
                std::memcpy(pad, src + t, static_cast<size_t>(conv_kernel - 1 + T - t) * sizeof(float));
                fv_store(v, fv_add(dot_f32_lanes(wd, pad, 1, conv_kernel), fv_set1(bd)));
                for (int j = 0; t < T; ++t, ++j) s_tmp_[static_cast<size_t>(t) * d_model + d] = v[j];
            }
            if (conv_cache) std::memcpy(conv_cache + static_cast<size_t>(d) * km1, src + T, static_cast<size_t>(km1) * sizeof(float));
        });
        layernorm(s_tmp_.data(), blk.conv_n2, s_tmp_.data(), T, ln_eps, pool_);
        silu_vec(s_tmp_.data(), static_cast<size_t>(T) * d_model);
        linear_i8_gemm(s_tmp_.data(), T, blk.conv_pw2, s_x_.data(), qb_, pool_, true, 1.0f);
    }

    void apply_self_cond(int T, bool use_quant) {
        if (use_quant) linear_i8_gemm(s_x_.data(), T, head_q, s_logits_.data(), qb_, pool_);
        else linear_f32_gemm(s_x_.data(), T, head, s_logits_.data(), pool_);
        for (int t = 0; t < T; ++t) softmax_row(s_logits_.data() + static_cast<size_t>(t) * vocab_size, vocab_size);
        if (use_quant) linear_i8_gemm(s_logits_.data(), T, sc_proj_q, s_x_.data(), qb_, pool_, true, 1.0f);
        else linear_f32_gemm(s_logits_.data(), T, sc_proj, s_x_.data(), pool_, true);
    }
};

// ============================================================================
// Shrota AuxAED Rescorer Model
// ============================================================================
struct AedLayer {
    LayerNormF32 norm1, norm2, norm3;
    LinearI8 sa_q, sa_k, sa_v, sa_o;
    LinearI8 ca_q, ca_k, ca_v, ca_o;
    LinearI8 linear1, linear2;
};

class AedModel {
public:
    int d_model = 0, n_layers = 0, n_heads = 0, dh = 0, d_ff = 0;
    int vocab_size = 0, bos_id = 0, eos_id = 0, pad_id = 0, max_len = 512;
    float ln_eps = 1e-5f;

    const float* embed_w = nullptr;
    std::vector<float> pe;
    std::vector<AedLayer> layers;
    LayerNormF32 final_norm;
    LinearI8 out_proj;

    void set_threads(int n) { pool_.set_threads(n); }

    bool load(GGUFFile&& gguf, std::string& err) {
        gguf_ = std::move(gguf);
        if (gguf_.get_str("general.architecture") != "shrota-aed") {
            err = "expected general.architecture=shrota-aed"; return false;
        }
        d_model = static_cast<int>(gguf_.get_u32("aed.d_model", 288));
        n_layers = static_cast<int>(gguf_.get_u32("aed.n_layers", 3));
        n_heads = static_cast<int>(gguf_.get_u32("aed.n_heads", 4));
        d_ff = static_cast<int>(gguf_.get_u32("aed.d_ff", 1152));
        vocab_size = static_cast<int>(gguf_.get_u32("aed.vocab_size", 512));
        max_len = static_cast<int>(gguf_.get_u32("aed.max_len", 512));
        ln_eps = gguf_.get_f32("aed.ln_eps", 1e-5f);
        if (vocab_size < 1 || vocab_size > 1 << 20) { err = "bad aed vocab_size"; return false; }
        bos_id = vocab_size; eos_id = vocab_size + 1; pad_id = vocab_size + 2;
        if (n_heads <= 0 || d_model <= 0 || d_model % n_heads != 0) { err = "bad aed d_model/n_heads"; return false; }
        if (n_layers < 1 || n_layers > 1024 || max_len < 1 || max_len > 65536) { err = "bad aed layer count or length"; return false; }
        dh = d_model / n_heads;

        const auto* te = gguf_.find("embed.weight");
        if (!te || te->type != GGML_TYPE_F32 || te->numel() != static_cast<int64_t>(vocab_size + 3) * d_model) {
            err = "missing/bad embed.weight"; return false;
        }
        embed_w = reinterpret_cast<const float*>(te->ptr);

        layers.resize(n_layers);
        for (int i = 0; i < n_layers; ++i) {
            std::string gp = "dec." + std::to_string(i);
            auto& l = layers[i];
            if (!l.norm1.load(gguf_, gp + ".norm1", d_model, err)) return false;
            if (!l.norm2.load(gguf_, gp + ".norm2", d_model, err)) return false;
            if (!l.norm3.load(gguf_, gp + ".norm3", d_model, err)) return false;
            if (!l.sa_q.load(gguf_, gp + ".sa_q", d_model, d_model, true, err)) return false;
            if (!l.sa_k.load(gguf_, gp + ".sa_k", d_model, d_model, true, err)) return false;
            if (!l.sa_v.load(gguf_, gp + ".sa_v", d_model, d_model, true, err)) return false;
            if (!l.sa_o.load(gguf_, gp + ".sa_o", d_model, d_model, true, err)) return false;
            if (!l.ca_q.load(gguf_, gp + ".ca_q", d_model, d_model, true, err)) return false;
            if (!l.ca_k.load(gguf_, gp + ".ca_k", d_model, d_model, true, err)) return false;
            if (!l.ca_v.load(gguf_, gp + ".ca_v", d_model, d_model, true, err)) return false;
            if (!l.ca_o.load(gguf_, gp + ".ca_o", d_model, d_model, true, err)) return false;
            if (!l.linear1.load(gguf_, gp + ".linear1", d_ff, d_model, true, err)) return false;
            if (!l.linear2.load(gguf_, gp + ".linear2", d_model, d_ff, true, err)) return false;
        }
        if (!final_norm.load(gguf_, "norm", d_model, err)) return false;
        if (!out_proj.load(gguf_, "out", vocab_size + 2, d_model, true, err)) return false;

        build_pe(max_len);
        return true;
    }

    int score_hypotheses(
        const float* enc_hidden, int T_enc,
        const int32_t* ys_in, const float* ys_mask,
        int N, int S, float* out_scores)
    {
        if (N <= 0 || S <= 0 || T_enc <= 0) return -1;
        if (S > static_cast<int>(pe.size() / d_model)) build_pe(S);

        const int Vout = vocab_size + 2;
        const int M = N * S;
        const float emb_scale = std::sqrt(static_cast<float>(d_model));
        const float attn_scale = 1.0f / std::sqrt(static_cast<float>(dh));

        std::vector<float> x(static_cast<size_t>(M) * d_model);
        std::vector<float> tmp(static_cast<size_t>(M) * d_model);
        std::vector<float> q(static_cast<size_t>(M) * d_model);
        std::vector<float> k(static_cast<size_t>(M) * d_model);
        std::vector<float> v(static_cast<size_t>(M) * d_model);
        std::vector<float> attn(static_cast<size_t>(M) * d_model);
        std::vector<float> ff(static_cast<size_t>(M) * d_ff);
        std::vector<float> ca_k(static_cast<size_t>(T_enc) * d_model);
        std::vector<float> ca_v(static_cast<size_t>(T_enc) * d_model);
        std::vector<float> sa_kh(static_cast<size_t>(S) * dh);
        std::vector<float> sa_vh(static_cast<size_t>(S) * dh);
        const size_t keys_len = keys_size(T_enc, dh);
        std::vector<float> ca_kh(n_heads * keys_len);
        std::vector<float> ca_vh(static_cast<size_t>(T_enc) * d_model);
        std::vector<float> sc_buf(static_cast<size_t>(std::max(S, T_enc)));

        QuantBuf qb;
        qb.ensure(static_cast<size_t>(std::max(M, T_enc)) * std::max(d_model, d_ff));

        for (int n = 0; n < N; ++n) {
            for (int s = 0; s < S; ++s) {
                int id = ys_in[n * S + s];
                if (id < 0 || id >= vocab_size + 3) id = pad_id;
                const float* e = embed_w + static_cast<size_t>(id) * d_model;
                const float* p = pe.data() + static_cast<size_t>(s) * d_model;
                float* dst = x.data() + static_cast<size_t>(n * S + s) * d_model;
                for (int d = 0; d < d_model; ++d) dst[d] = e[d] * emb_scale + p[d];
            }
        }

        for (int li = 0; li < n_layers; ++li) {
            const auto& l = layers[li];

            layernorm(x.data(), l.norm1, tmp.data(), M, ln_eps, pool_);
            linear_i8_gemm(tmp.data(), M, l.sa_q, q.data(), qb, pool_);
            linear_i8_gemm(tmp.data(), M, l.sa_k, k.data(), qb, pool_);
            linear_i8_gemm(tmp.data(), M, l.sa_v, v.data(), qb, pool_);
            for (int n = 0; n < N; ++n) {
                for (int h = 0; h < n_heads; ++h) {
                    for (int t = 0; t < S; ++t) {
                        const size_t src = static_cast<size_t>(n * S + t) * d_model + h * dh;
                        std::memcpy(sa_kh.data() + static_cast<size_t>(t) * dh, k.data() + src, static_cast<size_t>(dh) * sizeof(float));
                        std::memcpy(sa_vh.data() + static_cast<size_t>(t) * dh, v.data() + src, static_cast<size_t>(dh) * sizeof(float));
                    }
                    for (int qi = 0; qi < S; ++qi) {
                        const float* qr = q.data() + static_cast<size_t>(n * S + qi) * d_model + h * dh;
                        dot_rows_f32(qr, sa_kh.data(), qi + 1, dh, sc_buf.data());
                        for (int ki = 0; ki < S; ++ki) {
                            bool masked = (ki > qi) || (ys_mask[n * S + ki] <= 0.0f);
                            sc_buf[ki] = masked ? -1e9f : sc_buf[ki] * attn_scale;
                        }
                        softmax_row(sc_buf.data(), S);
                        weighted_rows_f32(sc_buf.data(), sa_vh.data(), S, dh,
                                          attn.data() + static_cast<size_t>(n * S + qi) * d_model + h * dh);
                    }
                }
            }
            linear_i8_gemm(attn.data(), M, l.sa_o, x.data(), qb, pool_, true, 1.0f);

            // Cross-attention: compute ca_k and ca_v ONCE from enc_hidden [T_enc, D]!
            layernorm(x.data(), l.norm2, tmp.data(), M, ln_eps, pool_);
            linear_i8_gemm(tmp.data(), M, l.ca_q, q.data(), qb, pool_);
            linear_i8_gemm(enc_hidden, T_enc, l.ca_k, ca_k.data(), qb, pool_);
            linear_i8_gemm(enc_hidden, T_enc, l.ca_v, ca_v.data(), qb, pool_);

            // Contiguous per-head K/V, shared by all N hypotheses.
            for (int h = 0; h < n_heads; ++h) {
                pack_keys(ca_k.data() + h * dh, static_cast<size_t>(d_model), T_enc, dh, ca_kh.data() + h * keys_len);
                for (int t = 0; t < T_enc; ++t)
                    std::memcpy(ca_vh.data() + (static_cast<size_t>(h) * T_enc + t) * dh, ca_v.data() + static_cast<size_t>(t) * d_model + h * dh,
                                static_cast<size_t>(dh) * sizeof(float));
            }

            pool_.parallel_for(N * n_heads, static_cast<int64_t>(M) * T_enc * d_model * 2, [&](int nh) {
                int n = nh / n_heads, h = nh % n_heads;
                const size_t at = static_cast<size_t>(n) * S * d_model + h * dh;
                std::vector<float> scores(static_cast<size_t>(kQueryTile) * T_enc);
                attend(q.data() + at, static_cast<size_t>(d_model), S, ca_kh.data() + h * keys_len, ca_vh.data() + static_cast<size_t>(h) * T_enc * dh,
                       T_enc, dh, attn_scale, scores.data(), attn.data() + at, static_cast<size_t>(d_model));
            });
            linear_i8_gemm(attn.data(), M, l.ca_o, x.data(), qb, pool_, true, 1.0f);

            layernorm(x.data(), l.norm3, tmp.data(), M, ln_eps, pool_);
            linear_i8_gemm(tmp.data(), M, l.linear1, ff.data(), qb, pool_);
            gelu_vec(ff.data(), ff.size());
            linear_i8_gemm(ff.data(), M, l.linear2, x.data(), qb, pool_, true, 1.0f);
        }

        layernorm(x.data(), final_norm, tmp.data(), M, ln_eps, pool_);
        std::vector<float> logits(static_cast<size_t>(M) * Vout);
        linear_i8_gemm(tmp.data(), M, out_proj, logits.data(), qb, pool_);

        std::vector<float> lp_row(Vout);
        for (int n = 0; n < N; ++n) {
            float sum = 0.0f;
            for (int s = 0; s < S; ++s) {
                if (ys_mask[n * S + s] <= 0.0f) continue;
                int target = eos_id;
                if (s + 1 < S && ys_mask[n * S + s + 1] > 0.0f) target = ys_in[n * S + s + 1];
                if (target < 0 || target >= Vout) target = eos_id;
                log_softmax_row(logits.data() + static_cast<size_t>(n * S + s) * Vout, lp_row.data(), Vout);
                sum += lp_row[target];
            }
            out_scores[n] = sum;
        }
        return 0;
    }

private:
    GGUFFile gguf_;
    ThreadPool pool_{1};

    void build_pe(int len) {
        pe.assign(static_cast<size_t>(len) * d_model, 0.0f);
        for (int p = 0; p < len; ++p)
            for (int i = 0; i < d_model; i += 2) {
                float div = std::exp(static_cast<float>(i) * (-std::log(10000.0f) / static_cast<float>(d_model)));
                pe[static_cast<size_t>(p) * d_model + i]     = std::sin(static_cast<float>(p) * div);
                pe[static_cast<size_t>(p) * d_model + i + 1] = std::cos(static_cast<float>(p) * div);
            }
    }
};

} // namespace shrota
